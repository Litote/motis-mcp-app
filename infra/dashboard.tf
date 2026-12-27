# CloudWatch dashboard of the MCP Lambda: calls, duration, cold starts, errors, calls and duration by tool and by data
# source, requests by MCP method and requests by client software; and the capacity of the table of the SNCF trains,
# overall and by feed. In the free tier: 3 dashboards, 10 custom metrics
# and alarms a month. Lambda has no metric of the cold starts: a metric filter takes the Init Duration of the REPORT
# lines (only on a cold start), its sample count is the number of cold starts. By tool, data source, method and client,
# Logs Insights queries rather than custom metrics with a dimension (beyond the free tier, and the endpoints of the
# real-time feeds and the clients are not a fixed list): billed per GB scanned (the log group over the time range of the
# dashboard) at each display, within the 5 GB of logs a month of the free tier at the current traffic.

locals {
  dashboard_period = 300
  lambda_metric    = ["AWS/Lambda", "Duration", "FunctionName", aws_lambda_function.mcp.function_name]
  init_metric      = [local.alarm_namespace, "InitDuration"]
  tool_metric      = [local.alarm_namespace, "ToolDuration"]
  log_source       = "SOURCE '${aws_cloudwatch_log_group.lambda.name}'"

  # Lines of the logger org.litote.motis.mcp.timing (see tool_duration)
  tools_query = <<-EOT
    ${local.log_source}
    | filter @message like /org\.litote\.motis\.mcp\.timing - /
    | parse @message /org\.litote\.motis\.mcp\.timing - (?<tool>\S+) \S+ in (?<duration>\d+) ms/
    | stats count(*) as calls, avg(duration) as avg_ms, pct(duration, 50) as p50_ms, pct(duration, 95) as p95_ms, max(duration) as max_ms by tool
    | sort calls desc
  EOT

  # Lines of the logger org.litote.motis.mcp.upstream, one by endpoint of a tool call (CallStats.endpointLines), e.g.
  # "INFO org.litote.motis.mcp.upstream - stoptimes for departures: 3 calls 1830 ms max 700 ms": endpoints of MOTIS
  # (Transitous) and of the real-time feeds (<feed>-load, <feed>-wait). tool_calls: the tool calls that called it
  upstream_query = <<-EOT
    ${local.log_source}
    | filter @message like /org\.litote\.motis\.mcp\.upstream - /
    | parse @message /org\.litote\.motis\.mcp\.upstream - (?<endpoint>\S+) for \S+: (?<n>\d+) calls (?<total>\d+) ms max (?<longest>\d+) ms/
    | stats sum(n) as calls, count(*) as tool_calls, sum(total) / sum(n) as avg_ms, max(longest) as max_ms, sum(total) as total_ms by endpoint
    | sort calls desc
  EOT

  # Lines of the logger org.litote.motis.mcp.requests, one per request (requestLine in the Lambda), e.g. "INFO
  # org.litote.motis.mcp.requests - POST /mcp/claude initialize 200 in 12 ms client=claude-ai protocol=2025-11-25": all
  # the requests, not only the tool calls (the invocations of the Lambda)
  requests_query = <<-EOT
    ${local.log_source}
    | filter @message like /org\.litote\.motis\.mcp\.requests - /
    | parse @message /org\.litote\.motis\.mcp\.requests - (?<http>\S+) (?<path>\S+) (?<rpc>\S+) (?<status>\d+) in (?<duration>\d+) ms/
    | stats count(*) as requests, avg(duration) as avg_ms, max(duration) as max_ms by rpc, http, path, status
    | sort requests desc
  EOT

  # Lines of the logger org.litote.motis.mcp.sncf.trains, one by refresh of a feed (SncfFeedRefresher), e.g. "INFO
  # org.litote.motis.mcp.sncf.trains - SNCF tracks trains: 1494 attributes, 12 set, 0 removed, 0 failed, 14.2 units, in
  # 2.1s since the start of the refresh", or "SNCF alerts trains: not written, ..." (another refresh writing, no time
  # left). units: the writes of the trains, state: the write of the state of the trains written, when given
  trains_query = <<-EOT
    SOURCE '${aws_cloudwatch_log_group.feeds.name}'
    | filter @message like /org\.litote\.motis\.mcp\.sncf\.trains - SNCF \S+ trains: /
    | parse @message /SNCF (?<feed>\S+) trains: (?<result>.*)/
    | parse result /(?<units>[\d.]+) units/
    | parse result /(?<state>[\d.]+) of the state/
    | parse result /(?<deferred_writes>\d+) deferred/
    | fields units + coalesce(state, 0) as total
    | stats count(*) as refreshes, count(units) as published, avg(total) as avg_units, pct(total, 95) as p95_units, max(total) as max_units, max(deferred_writes) as max_deferred by feed
    | sort feed
  EOT

  # The client software (clientInfo.name, given by the client) of the initialize requests, the connections, and of every
  # request of the stateless protocol (2026-07-28), which has no initialize: rpc tells them apart
  clients_query = <<-EOT
    ${local.log_source}
    | filter @message like /org\.litote\.motis\.mcp\.requests - .* client=/
    | parse @message /(?<path>\/mcp\S*) (?<rpc>\S+) \d+ in \d+ ms client=(?<client>\S+) protocol=(?<protocol>\S+)/
    | stats count(*) as requests by client, protocol, rpc, path
    | sort requests desc
  EOT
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
  depends_on = [aws_cloudwatch_log_metric_filter.cold_start, aws_cloudwatch_log_metric_filter.tool_duration, aws_cloudwatch_log_metric_filter.upstream_requests, aws_cloudwatch_log_metric_filter.marker, aws_cloudwatch_log_metric_filter.upstream_paused]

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
        type   = "log"
        x      = 0
        y      = 18
        width  = 12
        height = 8
        properties = {
          title  = "Calls and duration (ms) by tool"
          region = var.aws_region
          view   = "table"
          query  = replace(trimspace(local.tools_query), "\n", " ")
        }
      },
      {
        type   = "log"
        x      = 12
        y      = 18
        width  = 12
        height = 8
        properties = {
          title  = "Calls and duration (ms) by data source (Transitous, real-time feeds)"
          region = var.aws_region
          view   = "table"
          query  = replace(trimspace(local.upstream_query), "\n", " ")
        }
      },
      {
        type   = "log"
        x      = 0
        y      = 26
        width  = 12
        height = 8
        properties = {
          title  = "Requests by MCP method (all the invocations, not only the tool calls)"
          region = var.aws_region
          view   = "table"
          query  = replace(trimspace(local.requests_query), "\n", " ")
        }
      },
      {
        type   = "log"
        x      = 12
        y      = 26
        width  = 12
        height = 8
        properties = {
          title  = "Requests giving their client software (initialize, stateless protocol)"
          region = var.aws_region
          view   = "table"
          query  = replace(trimspace(local.clients_query), "\n", " ")
        }
      },
      {
        type   = "metric"
        x      = 0
        y      = 34
        width  = 12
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
      # Requests to MOTIS (Transitous) of the tool calls (alerts.tf): sent, failed (429, 502, 503, 504, no response), and
      # the pauses of the calls asked by MOTIS (429, or 503 with a Retry-After, UpstreamGuard.kt)
      {
        type   = "metric"
        x      = 12
        y      = 34
        width  = 12
        height = 6
        properties = {
          title  = "Requests to MOTIS (Transitous)"
          region = var.aws_region
          view   = "timeSeries"
          period = local.dashboard_period
          stat   = "Sum"
          metrics = [
            [local.alarm_namespace, "UpstreamRequests", { label = "Requests" }],
            [local.alarm_namespace, "UpstreamErrors", { label = "Failed", yAxis = "right" }],
            [local.alarm_namespace, "UpstreamPaused", { label = "Pauses", yAxis = "right" }],
          ]
          yAxis = { left = { min = 0 }, right = { min = 0 } }
        }
      },
      # Capacity of the table of the SNCF trains (feeds.tf): the units consumed a second, on average over each period,
      # against the provisioned ones (the free tier). The writes of the refreshes come by bursts: a period of 5 minutes
      # smooths them, the reserve of the table (5 minutes of unused capacity) absorbs them
      {
        type   = "metric"
        x      = 0
        y      = 40
        width  = 12
        height = 6
        properties = {
          title  = "SNCF trains table: writes (units a second)"
          region = var.aws_region
          view   = "timeSeries"
          period = local.dashboard_period
          metrics = [
            [{ expression = "m1 / PERIOD(m1)", label = "Consumed", id = "e1" }],
            ["AWS/DynamoDB", "ConsumedWriteCapacityUnits", "TableName", aws_dynamodb_table.sncf_trains.name, { id = "m1", stat = "Sum", visible = false }],
            ["AWS/DynamoDB", "ProvisionedWriteCapacityUnits", "TableName", aws_dynamodb_table.sncf_trains.name, { stat = "Average", label = "Provisioned" }],
            ["AWS/DynamoDB", "WriteThrottleEvents", "TableName", aws_dynamodb_table.sncf_trains.name, { stat = "Sum", label = "Throttled", yAxis = "right" }],
          ]
          yAxis = { left = { min = 0 }, right = { min = 0 } }
        }
      },
      {
        type   = "metric"
        x      = 12
        y      = 40
        width  = 12
        height = 6
        properties = {
          title  = "SNCF trains table: reads (units a second)"
          region = var.aws_region
          view   = "timeSeries"
          period = local.dashboard_period
          metrics = [
            [{ expression = "m1 / PERIOD(m1)", label = "Consumed", id = "e1" }],
            ["AWS/DynamoDB", "ConsumedReadCapacityUnits", "TableName", aws_dynamodb_table.sncf_trains.name, { id = "m1", stat = "Sum", visible = false }],
            ["AWS/DynamoDB", "ProvisionedReadCapacityUnits", "TableName", aws_dynamodb_table.sncf_trains.name, { stat = "Average", label = "Provisioned" }],
            ["AWS/DynamoDB", "ReadThrottleEvents", "TableName", aws_dynamodb_table.sncf_trains.name, { stat = "Sum", label = "Throttled", yAxis = "right" }],
          ]
          yAxis = { left = { min = 0 }, right = { min = 0 } }
        }
      },
      # By feed: the units of a refresh, against its budget (SncfTrainPublisher.UNITS_PER_REFRESH: 400, whatever the
      # period of the feed); max_deferred: the most writes left to the next refreshes by one of them (a sum would count a
      # write deferred again by each refresh until written)
      {
        type   = "log"
        x      = 0
        y      = 46
        width  = 24
        height = 6
        properties = {
          title  = "SNCF trains written by feed: units a refresh (budget: 400 a refresh)"
          region = var.aws_region
          view   = "table"
          query  = replace(trimspace(local.trains_query), "\n", " ")
        }
      },
    ]
  })
}
