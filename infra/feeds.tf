# Real-time feeds of the SNCF refreshed out of the tool calls: EventBridge Scheduler runs the refresh function (the same
# executable as the MCP one, handler `refresh`), which downloads each feed, checks it and writes it to a bucket; the MCP
# function reads it from there (a read of about 1 MB rather than the download and the parsing of 14 MB of XML in a tool
# call: 3.4 s on average, 16 % of timeouts). A feed not refreshed for a while is downloaded by the MCP function again.
# The roles are created with the boundaries of bootstrap/ (apply it first).

locals {
  feeds_name = "${var.name}-feeds"
  # schedules of the feeds (SncfFeed.id), in the time zone of the SNCF, not between 1:00 and 4:00 (no trains)
  # the period of each feed is also in SncfFeed.period: the capacity of the table shared by its writes of the trains
  feed_schedules = {
    trip-updates = "cron(* 0,4-23 * * ? *)"
    tracks       = "cron(0/3 0,4-23 * * ? *)"
    alerts       = "cron(0/2 0,4-23 * * ? *)"
  }
}

# ─── Bucket ───────────────────────────────────────────────────────────────────

# Overwritten at each refresh: no versioning, nothing to keep
resource "aws_s3_bucket" "feeds" {
  bucket        = "${local.feeds_name}-${data.aws_caller_identity.current.account_id}"
  force_destroy = true
}

resource "aws_s3_bucket_public_access_block" "feeds" {
  bucket                  = aws_s3_bucket.feeds.id
  block_public_acls       = true
  block_public_policy     = true
  ignore_public_acls      = true
  restrict_public_buckets = true
}

data "aws_iam_policy_document" "feeds_bucket" {
  statement {
    sid       = "HttpsOnly"
    effect    = "Deny"
    actions   = ["s3:*"]
    resources = [aws_s3_bucket.feeds.arn, "${aws_s3_bucket.feeds.arn}/*"]

    principals {
      type        = "*"
      identifiers = ["*"]
    }

    condition {
      test     = "Bool"
      variable = "aws:SecureTransport"
      values   = ["false"]
    }
  }
}

resource "aws_s3_bucket_policy" "feeds" {
  bucket     = aws_s3_bucket.feeds.id
  policy     = data.aws_iam_policy_document.feeds_bucket.json
  depends_on = [aws_s3_bucket_public_access_block.feeds]
}

resource "aws_s3_bucket_server_side_encryption_configuration" "feeds" {
  bucket = aws_s3_bucket.feeds.id
  rule {
    apply_server_side_encryption_by_default {
      sse_algorithm = "AES256"
    }
  }
}

# The MCP function only reads the feeds. ListBucket: a feed not written yet is then a 404 (NoSuchKey, logged as
# missing), not a 403 (AccessDenied). Without condition on the prefix: absent from the context of a GetObject (only
# sncf/ in the bucket)
data "aws_iam_policy_document" "feeds_read" {
  statement {
    actions   = ["s3:GetObject"]
    resources = ["${aws_s3_bucket.feeds.arn}/sncf/*"]
  }

  statement {
    actions   = ["s3:ListBucket"]
    resources = [aws_s3_bucket.feeds.arn]
  }
}

resource "aws_iam_role_policy" "feeds_read" {
  name   = "feeds-read"
  role   = aws_iam_role.lambda.id
  policy = data.aws_iam_policy_document.feeds_read.json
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

# GetObject and ListBucket: the trains written of each feed, read back (a state not written yet then a 404)
data "aws_iam_policy_document" "feeds" {
  statement {
    actions   = ["s3:PutObject", "s3:GetObject"]
    resources = ["${aws_s3_bucket.feeds.arn}/sncf/*"]
  }

  statement {
    actions   = ["s3:ListBucket"]
    resources = [aws_s3_bucket.feeds.arn]
  }

  statement {
    actions   = ["dynamodb:UpdateItem"]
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
      MOTIS_SNCF_FEEDS_BUCKET = aws_s3_bucket.feeds.id
      MOTIS_SNCF_TRAINS_TABLE = aws_dynamodb_table.sncf_trains.name
      # AWS_REGION is set by Lambda
    }
  }

  # MOTIS_APP_LOG_LEVEL may be set by hand, without deploy: kept by the deploys
  lifecycle {
    ignore_changes = [environment[0].variables["MOTIS_APP_LOG_LEVEL"]]
  }

  depends_on = [aws_cloudwatch_log_group.feeds, aws_iam_role_policy.feeds]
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
# run comes within 3 minutes, a feed older than its limit is downloaded by the MCP function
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

# Failed refreshes for 15 minutes (the SNCF feed unavailable, a change of its format): the MCP function downloads the
# feed again, slower. A single period of 15 minutes, 3 failures at least: reached by each feed failing alone (5 runs of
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

# Trains of a feed not published (SNCF_TRAINS_NOT_PUBLISHED in the logs: the table or the state of the trains failing,
# e.g. a permission missing), unlike the refresh of the feed, which succeeds: the time of the feed in the table no longer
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
