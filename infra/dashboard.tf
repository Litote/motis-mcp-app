# CloudWatch dashboard of the MCP Lambda: calls, duration, cold starts, errors. In the free tier: 3 dashboards, 10
# custom metrics and alarms a month. Lambda has no metric of the cold starts: a metric filter takes the Init Duration
# of the REPORT lines (only on a cold start), its sample count is the number of cold starts. No Logs Insights query:
# billed per GB scanned, at each display of the dashboard.

locals {
  dashboard_period = 300
  lambda_metric    = ["AWS/Lambda", "Duration", "FunctionName", aws_lambda_function.mcp.function_name]
  init_metric      = [local.alarm_namespace, "InitDuration"]
  tool_metric      = [local.alarm_namespace, "ToolDuration"]
}

# Text format of the REPORT lines (tab separated), e.g. "REPORT RequestId: <id>  Duration: 144.07 ms  Billed Duration:
# 544 ms  Memory Size: 512 MB  Max Memory Used: 127 MB  Init Duration: 399.83 ms": the lines of the warm starts end
# before Init and do not match
resource "aws_cloudwatch_log_metric_filter" "cold_start" {
  name           = "${var.name}-cold-start"
  log_group_name = aws_cloudwatch_log_group.lambda.name
  pattern        = "[report=\"REPORT\", request_id_label=\"RequestId:\", request_id, duration_label=\"Duration:\", duration, duration_unit=\"ms\", billed_label1=\"Billed\", billed_label2=\"Duration:\", billed, billed_unit=\"ms\", memory_label1=\"Memory\", memory_label2=\"Size:\", memory, memory_unit=\"MB\", max_label1=\"Max\", max_label2=\"Memory\", max_label3=\"Used:\", max_memory, max_unit=\"MB\", init_label1=\"Init\", init_label2=\"Duration:\", init_duration, init_unit=\"ms\", ...]"

  metric_transformation {
    name      = "InitDuration"
    namespace = local.alarm_namespace
    value     = "$init_duration"
    unit      = "Milliseconds"
  }
}

# Duration of the tool calls, from the line of the logger org.litote.motis.mcp.timing (always enabled, without the
# arguments), e.g. "INFO org.litote.motis.mcp.timing - departures ok in 840 ms upstream=3 [stoptimes 2×610ms max 700ms,
# geocode 120ms] cache [geocode 0/1, stationLines 1/1]". A single metric, all tools together: a dimension by tool would
# make a custom metric per tool, beyond the free tier. By tool or by endpoint, query the logs with Logs Insights.
resource "aws_cloudwatch_log_metric_filter" "tool_duration" {
  name           = "${var.name}-tool-duration"
  log_group_name = aws_cloudwatch_log_group.lambda.name
  pattern        = "[level=\"INFO\", logger=\"org.litote.motis.mcp.timing\", dash=\"-\", tool, outcome, in_label=\"in\", duration, duration_unit=\"ms\", ...]"

  metric_transformation {
    name      = "ToolDuration"
    namespace = local.alarm_namespace
    value     = "$duration"
    unit      = "Milliseconds"
  }
}

resource "aws_cloudwatch_dashboard" "lambda" {
  depends_on = [aws_cloudwatch_log_metric_filter.cold_start, aws_cloudwatch_log_metric_filter.tool_duration]

  dashboard_name = var.name
  dashboard_body = jsonencode({
    widgets = [
      {
        type   = "metric"
        x      = 0
        y      = 0
        width  = 12
        height = 6
        properties = {
          title  = "Calls"
          region = var.aws_region
          view   = "timeSeries"
          period = local.dashboard_period
          stat   = "Sum"
          metrics = [
            ["AWS/Lambda", "Invocations", "FunctionName", aws_lambda_function.mcp.function_name, { label = "Invocations" }],
          ]
          yAxis = { left = { min = 0 } }
        }
      },
      {
        type   = "metric"
        x      = 12
        y      = 0
        width  = 12
        height = 6
        properties = {
          title  = "Duration (ms)"
          region = var.aws_region
          view   = "timeSeries"
          period = local.dashboard_period
          metrics = [
            concat(local.lambda_metric, [{ stat = "Minimum", label = "Min" }]),
            concat(local.lambda_metric, [{ stat = "Average", label = "Average" }]),
            concat(local.lambda_metric, [{ stat = "Maximum", label = "Max" }]),
          ]
          yAxis = { left = { min = 0 } }
        }
      },
      {
        type   = "metric"
        x      = 0
        y      = 6
        width  = 12
        height = 6
        properties = {
          title   = "Cold starts"
          region  = var.aws_region
          view    = "timeSeries"
          period  = local.dashboard_period
          metrics = [concat(local.init_metric, [{ stat = "SampleCount", label = "Cold starts" }])]
          yAxis   = { left = { min = 0 } }
        }
      },
      {
        type   = "metric"
        x      = 12
        y      = 6
        width  = 12
        height = 6
        properties = {
          title  = "Cold start init duration (ms)"
          region = var.aws_region
          view   = "timeSeries"
          period = local.dashboard_period
          metrics = [
            concat(local.init_metric, [{ stat = "Minimum", label = "Min" }]),
            concat(local.init_metric, [{ stat = "Average", label = "Average" }]),
            concat(local.init_metric, [{ stat = "Maximum", label = "Max" }]),
          ]
          yAxis = { left = { min = 0 } }
        }
      },
      {
        type   = "metric"
        x      = 0
        y      = 12
        width  = 24
        height = 6
        properties = {
          title  = "Tool call duration (ms)"
          region = var.aws_region
          view   = "timeSeries"
          period = local.dashboard_period
          metrics = [
            concat(local.tool_metric, [{ stat = "p50", label = "p50" }]),
            concat(local.tool_metric, [{ stat = "p95", label = "p95" }]),
            concat(local.tool_metric, [{ stat = "Maximum", label = "Max" }]),
          ]
          yAxis = { left = { min = 0 } }
        }
      },
      {
        type   = "metric"
        x      = 0
        y      = 18
        width  = 24
        height = 6
        properties = {
          title  = "Errors"
          region = var.aws_region
          view   = "timeSeries"
          period = local.dashboard_period
          stat   = "Sum"
          metrics = [
            # the handler failed (exception, timeout, out of memory)
            ["AWS/Lambda", "Errors", "FunctionName", aws_lambda_function.mcp.function_name, { label = "Errors" }],
            # 5xx answered on the function URL
            ["AWS/Lambda", "Url5xxCount", "FunctionName", aws_lambda_function.mcp.function_name, { label = "URL 5xx" }],
            # above the reserved concurrency, or all of them once the budget kill switch set it to 0
            ["AWS/Lambda", "Throttles", "FunctionName", aws_lambda_function.mcp.function_name, { label = "Throttles" }],
          ]
          yAxis = { left = { min = 0 } }
        }
      },
    ]
  })
}
