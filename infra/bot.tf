# Mastodon bots (their page in docs/): accounts answering their mentions asking for departures or a journey with the
# images of the tools. The servers of the accounts send a Web Push request to the function URL of the bot function (the
# same executable as the MCP one, handler `bot`) for each mention: signed by the server (VAPID) and encrypted for the
# bot, it is checked and answered there. A sweep every 15 minutes answers the mentions whose push was lost. The state
# (mentions answered, last mention swept, requests of each account in an hour, images of each bot in 30 minutes) is in
# the table bot_state.
# Each bot is configured by the SSM SecureString parameter /<name>/bot/<id>, written by hand after its enrolment (its
# token and its keys: not in the state of Terraform), read while the function runs: a parameter added makes a bot
# without a deploy, once the function exists (var.mastodon_bots, the ids expected).
# The roles are created with the boundaries of bootstrap/ (apply it first).

locals {
  bot_name    = "${var.name}-bot"
  bot_enabled = length(var.mastodon_bots) > 0
  bot_count   = local.bot_enabled ? 1 : 0
  # installation in self-service: through CloudFront (web.tf), its redirect URI on the custom domain
  bot_self_service = local.bot_enabled && var.mastodon_bot_self_service
  # alerts asked to the bots: a train followed, departures every morning
  bot_alerts       = local.bot_enabled && var.mastodon_bot_alerts
  bot_alerts_count = local.bot_alerts ? 1 : 0
}

# Pay per request: a few items a mention, the provisioned free tier taken by sncf_trains (main.tf)
resource "aws_dynamodb_table" "bot_state" {
  count        = local.bot_count
  name         = "${var.name}-bot-state"
  billing_mode = "PAY_PER_REQUEST"
  hash_key     = "k"

  attribute {
    name = "k"
    type = "S"
  }

  ttl {
    attribute_name = "expiresAt"
    enabled        = true
  }
}

# The alerts of the accounts (AlertStore): an item each, by account then number, and by the time of their next check in the
# index `due` (a single partition: a few hundred alerts at most). Pay per request, as bot_state. Deleted by the bot when
# an alert ends or is stopped, by their TTL otherwise.
resource "aws_dynamodb_table" "bot_alerts" {
  count        = local.bot_alerts_count
  name         = "${var.name}-bot-alerts"
  billing_mode = "PAY_PER_REQUEST"
  hash_key     = "owner"
  range_key    = "number"

  attribute {
    name = "owner"
    type = "S"
  }

  attribute {
    name = "number"
    type = "N"
  }

  attribute {
    name = "due"
    type = "S"
  }

  attribute {
    name = "nextAt"
    type = "N"
  }

  global_secondary_index {
    name            = "due"
    projection_type = "ALL"

    key_schema {
      attribute_name = "due"
      key_type       = "HASH"
    }

    key_schema {
      attribute_name = "nextAt"
      key_type       = "RANGE"
    }
  }

  ttl {
    attribute_name = "expiresAt"
    enabled        = true
  }
}

# ─── Bot function ─────────────────────────────────────────────────────────────

resource "aws_cloudwatch_log_group" "bot" {
  count             = local.bot_count
  name              = "/aws/lambda/${local.bot_name}"
  retention_in_days = var.log_retention_days
}

resource "aws_iam_role" "bot" {
  count              = local.bot_count
  name               = local.bot_name
  assume_role_policy = data.aws_iam_policy_document.assume_role.json
  # Created by bootstrap/: the deploy role can only create this role with it
  permissions_boundary = "arn:aws:iam::${data.aws_caller_identity.current.account_id}:policy/${local.bot_name}-boundary"
}

# The tools in the function (the caches of the MCP function), the state of the bots, their configurations (SecureString
# of the AWS managed key aws/ssm: decrypted through SSM without a KMS permission)
data "aws_iam_policy_document" "bot" {
  count = local.bot_count

  statement {
    actions   = ["dynamodb:GetItem", "dynamodb:PutItem"]
    resources = [aws_dynamodb_table.city_stations.arn, aws_dynamodb_table.response_cache.arn]
  }

  statement {
    actions   = ["dynamodb:BatchGetItem", "dynamodb:GetItem"]
    resources = [aws_dynamodb_table.sncf_trains.arn]
  }

  statement {
    # GetItem: the accounts asking replies without images (pref#text#…)
    actions   = ["dynamodb:GetItem", "dynamodb:PutItem", "dynamodb:UpdateItem", "dynamodb:DeleteItem"]
    resources = [aws_dynamodb_table.bot_state[0].arn]
  }

  dynamic "statement" {
    for_each = aws_dynamodb_table.bot_alerts
    content {
      actions   = ["dynamodb:PutItem", "dynamodb:DeleteItem"]
      resources = [statement.value.arn]
    }
  }

  dynamic "statement" {
    for_each = aws_dynamodb_table.bot_alerts
    content {
      actions   = ["dynamodb:Query"]
      resources = [statement.value.arn, "${statement.value.arn}/index/due"]
    }
  }

  # The configurations of the bots installed in self-service, written by the function (ids s-<random>), removed when
  # uninstalled or idle: never those of the bots of the operator
  dynamic "statement" {
    for_each = local.bot_self_service ? [1] : []
    content {
      actions   = ["ssm:PutParameter", "ssm:DeleteParameter"]
      resources = ["arn:aws:ssm:${var.aws_region}:${data.aws_caller_identity.current.account_id}:parameter/${var.name}/bot/s-*"]
    }
  }

  # The parameters of every bot, read at each sweep and for a push to a bot not known (once a minute at most): a bot is
  # added by its parameter alone, without a deploy
  statement {
    actions = ["ssm:GetParametersByPath"]
    resources = [
      "arn:aws:ssm:${var.aws_region}:${data.aws_caller_identity.current.account_id}:parameter/${var.name}/bot",
      "arn:aws:ssm:${var.aws_region}:${data.aws_caller_identity.current.account_id}:parameter/${var.name}/bot/*",
    ]
  }

  statement {
    actions   = ["logs:CreateLogStream", "logs:PutLogEvents"]
    resources = ["${aws_cloudwatch_log_group.bot[0].arn}:*"]
  }
}

resource "aws_iam_role_policy" "bot" {
  count  = local.bot_count
  name   = "bot"
  role   = aws_iam_role.bot[0].id
  policy = data.aws_iam_policy_document.bot[0].json
}

# A single instance at a time: the bots answer a few mentions a minute at most, the kill switch of the budget (budget.tf)
# sets it to 0
resource "aws_lambda_function" "bot" {
  count         = local.bot_count
  function_name = local.bot_name
  role          = aws_iam_role.bot[0].arn

  filename         = var.lambda_zip
  source_code_hash = filebase64sha256(var.lambda_zip)

  runtime       = "provided.al2023"
  handler       = "bot"
  architectures = [var.architecture]
  memory_size   = var.memory_mb
  timeout       = 60

  # the pushes of every bot, the sweep and the installation in self-service; 968 unreserved in the account
  reserved_concurrent_executions = 4

  environment {
    variables = merge({
      MOTIS_APP_CONTACT          = var.motis_app_contact
      MOTIS_APP_VERSION          = local.app_version
      MOTIS_BASE_URL             = var.motis_base_url
      MOTIS_LOG_LEVEL            = var.motis_log_level
      MOTIS_CITY_STATIONS_TABLE  = aws_dynamodb_table.city_stations.name
      MOTIS_RESPONSE_CACHE_TABLE = aws_dynamodb_table.response_cache.name
      MOTIS_SNCF_TRAINS_TABLE    = aws_dynamodb_table.sncf_trains.name
      MOTIS_BOTS                 = join(",", sort(tolist(var.mastodon_bots)))
      MOTIS_BOT_PARAMETER_PREFIX = "/${var.name}/bot/"
      MOTIS_BOT_TABLE            = aws_dynamodb_table.bot_state[0].name
      # its unexpected errors (reports.tf)
      MOTIS_REPORTS_BUCKET = aws_s3_bucket.reports.id
      # limits (MastodonBot.Limits): per account, and per bot under the media uploads allowed by its server
      MOTIS_BOT_REQUESTS_PER_HOUR     = tostring(var.mastodon_bot_requests_per_hour)
      MOTIS_BOT_IMAGES_PER_30_MINUTES = tostring(var.mastodon_bot_images_per_30_minutes)
      # AWS_REGION is set by Lambda
      }, local.optional_env, local.bot_self_service ? {
      # installation in self-service (BotInstall): through CloudFront only, which sends this secret (web.tf)
      MOTIS_BOT_SELF_SERVICE     = "true"
      MOTIS_BOT_SELF_SERVICE_MAX = tostring(var.mastodon_bot_self_service_max)
      # answers of the bots installed in self-service together (MastodonBot.Shared)
      MOTIS_BOT_SELF_SERVICE_REQUESTS_PER_HOUR = tostring(var.mastodon_bot_self_service_requests_per_hour)
      MOTIS_ORIGIN_SECRET                      = random_password.origin_secret.result
      } : {}, local.bot_alerts ? {
      # alerts asked to the bots of the operator (Alerts), checked every minute (aws_scheduler_schedule.bot_alerts)
      MOTIS_BOT_ALERTS_TABLE = aws_dynamodb_table.bot_alerts[0].name
    } : {})
  }

  # MOTIS_APP_LOG_LEVEL may be set by hand, without deploy: kept by the deploys
  lifecycle {
    ignore_changes = [environment[0].variables["MOTIS_APP_LOG_LEVEL"]]
  }

  depends_on = [aws_cloudwatch_log_group.bot, aws_iam_role_policy.bot, aws_iam_role_policy.bot_errors_write]
}

# The endpoint of the pushes, /bot/push/<id>: public, as the servers of the accounts call it; a push not signed by the
# server of its bot is rejected (401) before any work
resource "aws_lambda_function_url" "bot" {
  count              = local.bot_count
  function_name      = aws_lambda_function.bot[0].function_name
  authorization_type = "NONE"
}

resource "aws_lambda_permission" "bot_function_url" {
  count                  = local.bot_count
  statement_id           = "FunctionUrlPublicAccess"
  action                 = "lambda:InvokeFunctionUrl"
  function_name          = aws_lambda_function.bot[0].function_name
  principal              = "*"
  function_url_auth_type = "NONE"
}

resource "aws_lambda_permission" "bot_function_url_invoke" {
  count                    = local.bot_count
  statement_id             = "FunctionUrlInvokeFunction"
  action                   = "lambda:InvokeFunction"
  function_name            = aws_lambda_function.bot[0].function_name
  principal                = "*"
  invoked_via_function_url = true
}

# ─── Sweep ────────────────────────────────────────────────────────────────────

resource "aws_iam_role" "bot_scheduler" {
  count              = local.bot_count
  name               = "${local.bot_name}-scheduler"
  assume_role_policy = data.aws_iam_policy_document.scheduler_assume_role.json
  # Created by bootstrap/: the deploy role can only create this role with it
  permissions_boundary = "arn:aws:iam::${data.aws_caller_identity.current.account_id}:policy/${local.bot_name}-scheduler-boundary"
}

data "aws_iam_policy_document" "bot_scheduler" {
  count = local.bot_count

  statement {
    actions   = ["lambda:InvokeFunction"]
    resources = [aws_lambda_function.bot[0].arn]
  }
}

resource "aws_iam_role_policy" "bot_scheduler" {
  count  = local.bot_count
  name   = "invoke-bot"
  role   = aws_iam_role.bot_scheduler[0].id
  policy = data.aws_iam_policy_document.bot_scheduler[0].json
}

# No retry: the next sweep comes within 15 minutes, and answers the mentions of a failed one
resource "aws_scheduler_schedule" "bot_sweep" {
  count = local.bot_count
  name  = "${local.bot_name}-sweep"

  schedule_expression = "rate(15 minutes)"

  flexible_time_window {
    mode = "OFF"
  }

  target {
    arn      = aws_lambda_function.bot[0].arn
    role_arn = aws_iam_role.bot_scheduler[0].arn
    input    = jsonencode({ sweep = true })

    retry_policy {
      maximum_retry_attempts = 0
    }
  }
}

# The alerts due, every minute. No retry: the next run comes a minute later, an alert not sent is still due
resource "aws_scheduler_schedule" "bot_alerts" {
  count = local.bot_alerts_count
  name  = "${local.bot_name}-alerts"

  schedule_expression = "rate(1 minute)"

  flexible_time_window {
    mode = "OFF"
  }

  target {
    arn      = aws_lambda_function.bot[0].arn
    role_arn = aws_iam_role.bot_scheduler[0].arn
    input    = jsonencode({ alerts = true })

    retry_policy {
      maximum_retry_attempts = 0
    }
  }
}

resource "aws_lambda_function_event_invoke_config" "bot" {
  count                        = local.bot_count
  function_name                = aws_lambda_function.bot[0].function_name
  maximum_retry_attempts       = 0
  maximum_event_age_in_seconds = 300
}

# ─── Alarm ────────────────────────────────────────────────────────────────────

# Mentions not answered for 30 minutes ("Bot failure" in the logs: a token revoked, the server of a bot unreachable, a
# reply failing): 3 at least, not a single reply failing (tried again by the next sweep)
resource "aws_cloudwatch_log_metric_filter" "bot_failures" {
  count          = local.bot_count
  name           = "${local.bot_name}-failures"
  log_group_name = aws_cloudwatch_log_group.bot[0].name
  pattern        = "\"Bot failure\""

  metric_transformation {
    name      = "BotFailures"
    namespace = local.alarm_namespace
    value     = "1"
    unit      = "Count"
  }
}

# The unexpected errors of the bots (ERROR_REPORT, ErrorReports.kt), counted in the metric of the problem-report alarm
# (alerts.tf): the same metric, no new one
resource "aws_cloudwatch_log_metric_filter" "bot_error_reports" {
  count          = local.bot_count
  name           = "${local.bot_name}-error-reports"
  log_group_name = aws_cloudwatch_log_group.bot[0].name
  pattern        = "\"ERROR_REPORT\""

  metric_transformation {
    name      = local.marker_alarms.problem-report.metric
    namespace = local.alarm_namespace
    value     = "1"
    unit      = "Count"
  }
}

resource "aws_cloudwatch_metric_alarm" "bot_failures" {
  count             = local.bot_count
  alarm_name        = "${local.bot_name}-failures"
  alarm_description = "Mentions of the Mastodon bots not answered: see the logs of ${aws_cloudwatch_log_group.bot[0].name}."

  namespace           = local.alarm_namespace
  metric_name         = "BotFailures"
  statistic           = "Sum"
  period              = 1800
  evaluation_periods  = 1
  threshold           = 3
  comparison_operator = "GreaterThanOrEqualToThreshold"
  treat_missing_data  = "notBreaching"

  alarm_actions = [aws_sns_topic.alerts.arn]

  depends_on = [aws_cloudwatch_log_metric_filter.bot_failures]
}
