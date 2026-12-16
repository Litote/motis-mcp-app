# Real-time feeds of the SNCF refreshed out of the tool calls: EventBridge Scheduler runs the refresh function (the same
# executable as the MCP one, handler `refresh`), which downloads each feed, checks it and writes its trains that changed
# to the table sncf_trains (main.tf), the state of the trains written kept there too; the MCP function reads the
# trains of a tool call (rather than the download and the parsing of 14 MB of XML in a tool call: 3.4 s on average, 16 %
# of timeouts). A feed not refreshed for a while gives no real time.
# The roles are created with the boundaries of bootstrap/ (apply it first).

locals {
  feeds_name = "${var.name}-feeds"
  # schedules of the feeds (SncfFeed.id), in the time zone of the SNCF, not between 1:00 and 4:00 (no trains)
  # the tracks and the alerts every 3 minutes, one minute apart: never at the same time, the trip updates (every minute)
  # with one of them at most, their writes within the capacity of the table (SncfTrainPublisher.UNITS_PER_REFRESH)
  feed_schedules = {
    trip-updates = "cron(* 0,4-23 * * ? *)"
    tracks       = "cron(0/3 0,4-23 * * ? *)"
    alerts       = "cron(1/3 0,4-23 * * ? *)"
  }
}

# ─── Refresh function ─────────────────────────────────────────────────────────

resource "aws_cloudwatch_log_group" "feeds" {
  name              = "/aws/lambda/${local.feeds_name}"
  retention_in_days = var.log_retention_days
}

resource "aws_iam_role" "feeds" {
  name               = local.feeds_name
  assume_role_policy = data.aws_iam_policy_document.assume_role.json
  # Created by bootstrap/: the deploy role can only create this role with it
  permissions_boundary = "arn:aws:iam::${data.aws_caller_identity.current.account_id}:policy/${local.feeds_name}-boundary"
}

# GetItem: the state of the trains written of each feed (item state#<attribute>), read back by the next refresh
data "aws_iam_policy_document" "feeds" {
  statement {
    actions   = ["dynamodb:UpdateItem", "dynamodb:GetItem"]
    resources = [aws_dynamodb_table.sncf_trains.arn]
  }

  statement {
    actions   = ["logs:CreateLogStream", "logs:PutLogEvents"]
    resources = ["${aws_cloudwatch_log_group.feeds.arn}:*"]
  }
}

resource "aws_iam_role_policy" "feeds" {
  name   = "feeds"
  role   = aws_iam_role.feeds.id
  policy = data.aws_iam_policy_document.feeds.json
}

# 1024 MB: twice the CPU of 512 MB for the parsing of the SIRI feed, about the same GB-s
resource "aws_lambda_function" "feeds" {
  function_name = local.feeds_name
  role          = aws_iam_role.feeds.arn

  filename         = var.lambda_zip
  source_code_hash = filebase64sha256(var.lambda_zip)

  runtime       = "provided.al2023"
  handler       = "refresh"
  architectures = [var.architecture]
  memory_size   = 1024
  timeout       = 60

  environment {
    variables = {
      MOTIS_APP_CONTACT       = var.motis_app_contact
      MOTIS_APP_VERSION       = local.app_version
      MOTIS_SNCF_TRAINS_TABLE = aws_dynamodb_table.sncf_trains.name
      # its unexpected errors (reports.tf)
      MOTIS_REPORTS_BUCKET = aws_s3_bucket.reports.id
      # AWS_REGION is set by Lambda
    }
  }

  # MOTIS_APP_LOG_LEVEL may be set by hand, without deploy: kept by the deploys
  lifecycle {
    ignore_changes = [environment[0].variables["MOTIS_APP_LOG_LEVEL"]]
  }

  depends_on = [aws_cloudwatch_log_group.feeds, aws_iam_role_policy.feeds, aws_iam_role_policy.feeds_reports_write]
}

# ─── Schedules ────────────────────────────────────────────────────────────────

data "aws_iam_policy_document" "scheduler_assume_role" {
  statement {
    effect  = "Allow"
    actions = ["sts:AssumeRole"]
    principals {
      type        = "Service"
      identifiers = ["scheduler.amazonaws.com"]
    }
    condition {
      test     = "StringEquals"
      variable = "aws:SourceAccount"
      values   = [data.aws_caller_identity.current.account_id]
    }
  }
}

resource "aws_iam_role" "feeds_scheduler" {
  name               = "${local.feeds_name}-scheduler"
  assume_role_policy = data.aws_iam_policy_document.scheduler_assume_role.json
  # Created by bootstrap/: the deploy role can only create this role with it
  permissions_boundary = "arn:aws:iam::${data.aws_caller_identity.current.account_id}:policy/${local.feeds_name}-scheduler-boundary"
}

data "aws_iam_policy_document" "feeds_scheduler" {
  statement {
    actions   = ["lambda:InvokeFunction"]
    resources = [aws_lambda_function.feeds.arn]
  }
}

resource "aws_iam_role_policy" "feeds_scheduler" {
  name   = "invoke-feeds"
  role   = aws_iam_role.feeds_scheduler.id
  policy = data.aws_iam_policy_document.feeds_scheduler.json
}

# No retry, neither by the scheduler nor by Lambda (an asynchronous call, retried twice by default, see below): the next
# run comes within 3 minutes
resource "aws_scheduler_schedule" "feeds" {
  for_each = local.feed_schedules
  name     = "${local.feeds_name}-${each.key}"

  schedule_expression          = each.value
  schedule_expression_timezone = "Europe/Paris"

  flexible_time_window {
    mode = "OFF"
  }

  target {
    arn      = aws_lambda_function.feeds.arn
    role_arn = aws_iam_role.feeds_scheduler.arn
    input    = jsonencode({ feed = each.key })

    retry_policy {
      maximum_retry_attempts = 0
    }
  }
}

# The scheduler calls the function asynchronously: without this, Lambda retries a failed run twice, which counts 3 errors
# for a single failure (the threshold of the alarm) and overlaps the next runs
resource "aws_lambda_function_event_invoke_config" "feeds" {
  function_name                = aws_lambda_function.feeds.function_name
  maximum_retry_attempts       = 0
  maximum_event_age_in_seconds = 60
}

# ─── Alarm ────────────────────────────────────────────────────────────────────

# Failed refreshes for 15 minutes (the SNCF feed unavailable, a change of its format): the real time ages, then is no
# longer given. A single period of 15 minutes, 3 failures at least: reached by each feed failing alone (5 runs of
# tracks, 7 or 8 of alerts, 15 of trip-updates), unlike periods of 5 minutes with 1 or 2 runs of tracks
resource "aws_cloudwatch_metric_alarm" "feeds_errors" {
  alarm_name        = "${local.feeds_name}-errors"
  alarm_description = "Refresh of the SNCF feeds failing: see the logs of ${aws_cloudwatch_log_group.feeds.name}."

  namespace           = "AWS/Lambda"
  metric_name         = "Errors"
  dimensions          = { FunctionName = aws_lambda_function.feeds.function_name }
  statistic           = "Sum"
  period              = 900
  evaluation_periods  = 1
  threshold           = 3
  comparison_operator = "GreaterThanOrEqualToThreshold"
  treat_missing_data  = "notBreaching"

  alarm_actions = [aws_sns_topic.alerts.arn]
}

# Writes of the trains throttled for 30 minutes beyond the capacity of the table and its reserve of 5 minutes: the
# refresh retries them (a train written late), but the capacity no longer suffices. Two periods of 15 minutes in a row:
# a full write of the trains (a first refresh, a state lost), throttled for a few minutes, raises one at most (each
# retry of the client counts).
resource "aws_cloudwatch_metric_alarm" "sncf_trains_write_throttles" {
  alarm_name        = "${var.name}-sncf-trains-write-throttles"
  alarm_description = "Writes of the SNCF trains throttled: raise the write capacity of ${aws_dynamodb_table.sncf_trains.name}."

  namespace           = "AWS/DynamoDB"
  metric_name         = "WriteThrottleEvents"
  dimensions          = { TableName = aws_dynamodb_table.sncf_trains.name }
  statistic           = "Sum"
  period              = 900
  evaluation_periods  = 2
  datapoints_to_alarm = 2
  threshold           = 100
  comparison_operator = "GreaterThanOrEqualToThreshold"
  treat_missing_data  = "notBreaching"

  alarm_actions = [aws_sns_topic.alerts.arn]
}

# Capacity of the table used on average beyond 60 % of the provisioned one for an hour: before the throttling, a sign
# that the feeds grew (more trains, more alerts) or the calls, the free tier of 25 units losing its margin. Raise the
# capacity, or lower SncfTrainPublisher.UNITS_PER_REFRESH (the writes then spread over more refreshes). See the
# dashboard: the units by feed. Periods of an hour: the average of the writes of the refreshes, by bursts
resource "aws_cloudwatch_metric_alarm" "sncf_trains_capacity" {
  for_each = {
    write = { metric = "ConsumedWriteCapacityUnits", provisioned = aws_dynamodb_table.sncf_trains.write_capacity }
    read  = { metric = "ConsumedReadCapacityUnits", provisioned = aws_dynamodb_table.sncf_trains.read_capacity }
  }
  alarm_name        = "${var.name}-sncf-trains-${each.key}-capacity"
  alarm_description = "${title(each.key)} capacity of ${aws_dynamodb_table.sncf_trains.name} used beyond 60 % for an hour: see the SNCF trains of the dashboard ${var.name}."

  evaluation_periods  = 1
  threshold           = 0.6 * each.value.provisioned
  comparison_operator = "GreaterThanThreshold"
  treat_missing_data  = "notBreaching"

  metric_query {
    id          = "units"
    expression  = "consumed / 3600"
    label       = "Units a second"
    return_data = true
  }

  metric_query {
    id = "consumed"
    metric {
      namespace   = "AWS/DynamoDB"
      metric_name = each.value.metric
      dimensions  = { TableName = aws_dynamodb_table.sncf_trains.name }
      stat        = "Sum"
      period      = 3600
    }
  }

  alarm_actions = [aws_sns_topic.alerts.arn]
}

# Trains of a feed not published (SNCF_TRAINS_NOT_PUBLISHED in the logs: the table or the state of the trains failing,
# e.g. a permission missing), unlike the download of the feed, which succeeds: the time of the feed in the table no longer
# advances, the calls without real time. 5 in 15 minutes: a feed failing for good (15 runs of trip-updates), not a
# read of the state failing once.
resource "aws_cloudwatch_log_metric_filter" "sncf_trains_not_published" {
  name           = "${local.feeds_name}-sncf-trains-not-published"
  log_group_name = aws_cloudwatch_log_group.feeds.name
  pattern        = "\"SNCF trains not published\""

  metric_transformation {
    name      = "SncfTrainsNotPublished"
    namespace = local.alarm_namespace
    value     = "1"
    unit      = "Count"
  }
}

resource "aws_cloudwatch_metric_alarm" "sncf_trains_not_published" {
  alarm_name        = "${var.name}-sncf-trains-not-published"
  alarm_description = "Trains of the SNCF not published to ${aws_dynamodb_table.sncf_trains.name}: see the logs of ${aws_cloudwatch_log_group.feeds.name}."

  namespace           = local.alarm_namespace
  metric_name         = "SncfTrainsNotPublished"
  statistic           = "Sum"
  period              = 900
  evaluation_periods  = 1
  threshold           = 5
  comparison_operator = "GreaterThanOrEqualToThreshold"
  treat_missing_data  = "notBreaching"

  alarm_actions = [aws_sns_topic.alerts.arn]

  depends_on = [aws_cloudwatch_log_metric_filter.sncf_trains_not_published]
}
