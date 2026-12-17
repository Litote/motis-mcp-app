# Abuse alarms, by e-mail (budget_alert_email): the Lambda logs a line with a marker when it rejects a request
# (RequestGuard.kt) or when MOTIS fails (UpstreamGuard.kt), counted by a metric filter; an alarm goes off when it counts
# its threshold in 5 minutes, and is notified once until it is back to OK. Without e-mail, the alarms are only visible in
# the CloudWatch console. The free tier of CloudWatch has 10 alarms and 10 custom metrics: the markers of an abuse or of
# a load too high share a single alarm, abuse, its e-mail not telling which one (see the logs).
#   alarm abuse, from the first in 5 minutes:
#   - origin rejected: the function URL called directly, without the origin header of CloudFront (logged once a
#     minute per instance)
#   - rate limited: a client above rate_limit_per_minute tool calls (logged once per client and per minute, with a
#     pseudonym of the client, no IP address)
#   - upstream paused: MOTIS asked to slow down (429, or 503 with a Retry-After), its calls paused for its Retry-After
#     (logged once per pause and per instance): the load sent to it is too high. Also a metric of its own, UpstreamPaused,
#     shown by the dashboard
#   alarms of their own:
#   - problem report: a problem reported from a view or the web chat (ProblemReports.kt), or an unexpected error of the
#     server, of the bots or of the views (ErrorReports.kt), to read in the bucket of reports.tf; not an abuse, a
#     functional error, apart from the abuse alarm
#   - upstream error: requests to MOTIS (Transitous) failed (429, 502, 503, 504, no response), from 5 in 5 minutes: a
#     server down or overloaded, one failure now and then is not worth an e-mail

locals {
  alarm_namespace = var.name
  marker_alarms = {
    # the problems reported by the users, and the unexpected errors (ErrorReports.kt): one alarm, within the free tier
    # of CloudWatch (10 metrics), the source of a report telling them apart (<view>-error, web-error, server-error…)
    problem-report = {
      marker      = "PROBLEM_REPORT"
      pattern     = "?PROBLEM_REPORT ?ERROR_REPORT"
      metric      = "ProblemReports"
      threshold   = 1
      description = "Problems reported from the views or the web chat, or unexpected errors (source ending with -error): see the bucket ${aws_s3_bucket.reports.id} (reports/<date>/), and the logs of ${aws_cloudwatch_log_group.lambda.name} (and of the bots)."
    }
    upstream-error = {
      marker      = "UPSTREAM_ERROR"
      metric      = "UpstreamErrors"
      threshold   = 5
      description = "Requests to MOTIS (${var.motis_base_url}) failed (429, 502, 503, 504, no response): see the logs of ${aws_cloudwatch_log_group.lambda.name}."
    }
  }
  abuse_markers = ["ORIGIN_REJECTED", "RATE_LIMITED", "UPSTREAM_PAUSED"]
}

# Another topic than the budget one: its subscription is the kill switch. Not encrypted: CloudWatch publishes to an
# encrypted topic only with a customer managed key (1 USD a month), and the messages only contain the alarm states
resource "aws_sns_topic" "alerts" {
  name = "${var.name}-alerts"
}

# To confirm from the e-mail sent by AWS
resource "aws_sns_topic_subscription" "alerts_email" {
  for_each  = toset(local.budget_emails)
  topic_arn = aws_sns_topic.alerts.arn
  protocol  = "email"
  endpoint  = each.value
}

resource "aws_cloudwatch_log_metric_filter" "marker" {
  for_each       = local.marker_alarms
  name           = "${var.name}-${each.key}"
  log_group_name = aws_cloudwatch_log_group.lambda.name
  pattern        = lookup(each.value, "pattern", "\"${each.value.marker}\"")

  metric_transformation {
    name      = each.value.metric
    namespace = local.alarm_namespace
    value     = "1"
    unit      = "Count"
  }
}

resource "aws_cloudwatch_metric_alarm" "marker" {
  for_each          = local.marker_alarms
  alarm_name        = "${var.name}-${each.key}"
  alarm_description = each.value.description

  namespace           = local.alarm_namespace
  metric_name         = each.value.metric
  statistic           = "Sum"
  period              = 300
  evaluation_periods  = 1
  threshold           = each.value.threshold
  comparison_operator = "GreaterThanOrEqualToThreshold"
  treat_missing_data  = "notBreaching"

  alarm_actions = [aws_sns_topic.alerts.arn]

  depends_on = [aws_cloudwatch_log_metric_filter.marker]
}

# The pauses of MOTIS alone, for the dashboard (its alarm is abuse)
resource "aws_cloudwatch_log_metric_filter" "upstream_paused" {
  name           = "${var.name}-upstream-paused"
  log_group_name = aws_cloudwatch_log_group.lambda.name
  pattern        = "\"UPSTREAM_PAUSED\""

  metric_transformation {
    name      = "UpstreamPaused"
    namespace = local.alarm_namespace
    value     = "1"
    unit      = "Count"
  }
}

# A line with any of the markers of abuse_markers (?"A" ?"B": one term or the other)
resource "aws_cloudwatch_log_metric_filter" "abuse_signals" {
  name           = "${var.name}-abuse"
  log_group_name = aws_cloudwatch_log_group.lambda.name
  pattern        = join(" ", [for marker in local.abuse_markers : "?\"${marker}\""])

  metric_transformation {
    name      = "AbuseSignals"
    namespace = local.alarm_namespace
    value     = "1"
    unit      = "Count"
  }
}

resource "aws_cloudwatch_metric_alarm" "abuse_signals" {
  alarm_name        = "${var.name}-abuse"
  alarm_description = "Requests to the function URL without the origin header of CloudFront (ORIGIN_REJECTED), clients above ${var.rate_limit_per_minute} tool calls a minute (RATE_LIMITED), or MOTIS (${var.motis_base_url}) asking to slow down (UPSTREAM_PAUSED, lower reserved_concurrency): see the markers in the logs of ${aws_cloudwatch_log_group.lambda.name}."

  namespace           = local.alarm_namespace
  metric_name         = "AbuseSignals"
  statistic           = "Sum"
  period              = 300
  evaluation_periods  = 1
  threshold           = 1
  comparison_operator = "GreaterThanOrEqualToThreshold"
  treat_missing_data  = "notBreaching"

  alarm_actions = [aws_sns_topic.alerts.arn]

  depends_on = [aws_cloudwatch_log_metric_filter.abuse_signals]
}

# Same filters and alarms, renamed: kept rather than replaced
moved {
  from = aws_cloudwatch_log_metric_filter.abuse["problem-report"]
  to   = aws_cloudwatch_log_metric_filter.marker["problem-report"]
}

moved {
  from = aws_cloudwatch_metric_alarm.abuse["problem-report"]
  to   = aws_cloudwatch_metric_alarm.marker["problem-report"]
}

moved {
  from = aws_cloudwatch_log_metric_filter.abuse["upstream-error"]
  to   = aws_cloudwatch_log_metric_filter.marker["upstream-error"]
}

moved {
  from = aws_cloudwatch_metric_alarm.abuse["upstream-error"]
  to   = aws_cloudwatch_metric_alarm.marker["upstream-error"]
}

moved {
  from = aws_cloudwatch_log_metric_filter.abuse["upstream-paused"]
  to   = aws_cloudwatch_log_metric_filter.upstream_paused
}

# Requests sent to MOTIS (Transitous) by the tool calls, from the lines of the logger org.litote.motis.mcp.upstream
# (CallStats.endpointLines, always enabled), e.g. "INFO org.litote.motis.mcp.upstream - stoptimes for departures: 7
# calls 618 ms max 193 ms": the endpoints of MOTIS only, not the real-time feeds of the SNCF (sncf-*) nor the shared
# cache (shared-*). The requests of the refresh of the feeds (feeds.tf) are not to MOTIS.
resource "aws_cloudwatch_log_metric_filter" "upstream_requests" {
  name           = "${var.name}-upstream-requests"
  log_group_name = aws_cloudwatch_log_group.lambda.name
  pattern        = "[level=\"INFO\", logger=\"org.litote.motis.mcp.upstream\", dash=\"-\", endpoint!=\"sncf-*\" && endpoint!=\"shared-*\", for_label=\"for\", tool, calls, calls_label=\"calls\", ...]"

  metric_transformation {
    name      = "UpstreamRequests"
    namespace = local.alarm_namespace
    value     = "$calls"
    unit      = "Count"
  }
}

# The load sent to MOTIS above upstream_requests_alarm_per_minute on average over 5 minutes: before it asks to slow
# down (alarm upstream-paused), a sign of an abuse or of a loop of a client
resource "aws_cloudwatch_metric_alarm" "upstream_requests" {
  alarm_name        = "${var.name}-upstream-requests"
  alarm_description = "More than ${var.upstream_requests_alarm_per_minute} requests a minute to MOTIS (${var.motis_base_url}) over 5 minutes: see the dashboard ${var.name}."

  namespace           = local.alarm_namespace
  metric_name         = "UpstreamRequests"
  statistic           = "Sum"
  period              = 300
  evaluation_periods  = 1
  threshold           = var.upstream_requests_alarm_per_minute * 5
  comparison_operator = "GreaterThanThreshold"
  treat_missing_data  = "notBreaching"

  alarm_actions = [aws_sns_topic.alerts.arn]

  depends_on = [aws_cloudwatch_log_metric_filter.upstream_requests]
}
