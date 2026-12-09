# Abuse alarms, by e-mail (budget_alert_email): the Lambda logs a line with a marker when it rejects a request
# (RequestGuard.kt) or when MOTIS fails (UpstreamGuard.kt), counted by a metric filter; an alarm goes off when it counts
# its threshold in 5 minutes, and is notified once until it is back to OK. Without e-mail, the alarms are only visible in the CloudWatch console.
#   - origin rejected: the function URL called directly, without the origin header of CloudFront (logged once a
#     minute per instance)
#   - rate limited: a client above rate_limit_per_minute tool calls (logged once per client and per minute, with a
#     pseudonym of the client, no IP address)
#   - problem report: a problem reported from a view or the web chat (ProblemReports.kt), to read in the bucket of
#     reports.tf; not an abuse, but the same alarm
#   - upstream error: requests to MOTIS (Transitous) failed (429, 502, 503, 504, no response), from 5 in 5 minutes: a
#     server down or overloaded, one failure now and then is not worth an e-mail
#   - upstream paused: MOTIS asked to slow down (429, or 503 with a Retry-After), its calls paused for its Retry-After
#     (logged once per pause and per instance): the load sent to it is too high

locals {
  alarm_namespace = var.name
  abuse_alarms = {
    origin-rejected = {
      marker      = "ORIGIN_REJECTED"
      metric      = "OriginRejected"
      threshold   = 1
      description = "Requests to the function URL without the origin header of CloudFront (called directly): see the logs of ${aws_cloudwatch_log_group.lambda.name}."
    }
    problem-report = {
      marker      = "PROBLEM_REPORT"
      metric      = "ProblemReports"
      threshold   = 1
      description = "Problems reported from the views or the web chat: see the bucket ${aws_s3_bucket.reports.id} (reports/<date>/), and the logs of ${aws_cloudwatch_log_group.lambda.name}."
    }
    rate-limited = {
      marker      = "RATE_LIMITED"
      metric      = "RateLimited"
      threshold   = 1
      description = "Clients above ${var.rate_limit_per_minute} tool calls a minute: see the logs of ${aws_cloudwatch_log_group.lambda.name}."
    }
    upstream-error = {
      marker      = "UPSTREAM_ERROR"
      metric      = "UpstreamErrors"
      threshold   = 5
      description = "Requests to MOTIS (${var.motis_base_url}) failed (429, 502, 503, 504, no response): see the logs of ${aws_cloudwatch_log_group.lambda.name}."
    }
    upstream-paused = {
      marker      = "UPSTREAM_PAUSED"
      metric      = "UpstreamPaused"
      threshold   = 1
      description = "MOTIS (${var.motis_base_url}) asked to slow down (429, or 503 with a Retry-After): its calls were paused. Lower the load sent to it: reserved_concurrency (the tool calls calling it at once)."
    }
  }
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

resource "aws_cloudwatch_log_metric_filter" "abuse" {
  for_each       = local.abuse_alarms
  name           = "${var.name}-${each.key}"
  log_group_name = aws_cloudwatch_log_group.lambda.name
  pattern        = "\"${each.value.marker}\""

  metric_transformation {
    name      = each.value.metric
    namespace = local.alarm_namespace
    value     = "1"
    unit      = "Count"
  }
}

resource "aws_cloudwatch_metric_alarm" "abuse" {
  for_each          = local.abuse_alarms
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

  depends_on = [aws_cloudwatch_log_metric_filter.abuse]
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
