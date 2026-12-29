# Once per AWS account (`make bootstrap`): the Terraform state bucket and the role assumed by the GitHub Actions deploy
# workflow through OIDC (no long-lived keys). Intentional local state: keep terraform.tfstate of this folder.

terraform {
  required_version = ">= 1.11"
  required_providers {
    aws = {
      source  = "hashicorp/aws"
      version = "~> 6.0"
    }
  }
}

provider "aws" {
  region = var.aws_region
  default_tags {
    tags = {
      Project   = var.name
      ManagedBy = "terraform-bootstrap"
    }
  }
}

variable "aws_region" {
  description = "AWS region of the state bucket and of the Lambda."
  type        = string
  default     = "eu-west-3"
}

variable "name" {
  description = "Name of the Lambda function (the deploy role is limited to the resources prefixed by it)."
  type        = string
  default     = "motis-mcp-app"
}

variable "github_repo" {
  description = "GitHub repository allowed to assume the deploy and plan roles (owner/name)."
  type        = string
  default     = "Litote/motis-mcp-app"
}

variable "github_sub_prefix" {
  description = "Prefix of the `sub` claim of the GitHub OIDC tokens. With immutable subject claims (`gh api repos/<owner>/<name>/actions/oidc/customization/sub`: `sub_claim_prefix`): repo:<owner>@<owner id>/<name>@<repo id>. null: repo:<github_repo> (legacy claims)."
  type        = string
  default     = "repo:Litote@19396028/motis-mcp-app@1415976904"
}

variable "create_github_oidc_provider" {
  description = "Creates the GitHub Actions OIDC identity provider. false: reuses the one of the account (a single provider per URL and account, e.g. already created for another project)."
  type        = bool
  default     = false
}

data "aws_caller_identity" "current" {}

locals {
  account_id = data.aws_caller_identity.current.account_id
  github_sub = coalesce(var.github_sub_prefix, "repo:${var.github_repo}")
  # Kill switch of the budget (infra/budget.tf): Lambda, role and log group
  kill_switch     = "${var.name}-kill-switch"
  kill_switch_log = "arn:aws:logs:${var.aws_region}:${local.account_id}:log-group:/aws/lambda/${local.kill_switch}"
  # Refresh of the SNCF feeds (infra/feeds.tf): Lambda, roles, log group, schedules
  feeds           = "${var.name}-feeds"
  feeds_scheduler = "${local.feeds}-scheduler"
  feeds_log       = "arn:aws:logs:${var.aws_region}:${local.account_id}:log-group:/aws/lambda/${local.feeds}"
  feeds_function  = "arn:aws:lambda:${var.aws_region}:${local.account_id}:function:${local.feeds}"
  # Mastodon bots (infra/bot.tf): Lambda, roles, log group, schedule, table
  bot           = "${var.name}-bot"
  bot_scheduler = "${local.bot}-scheduler"
  bot_log       = "arn:aws:logs:${var.aws_region}:${local.account_id}:log-group:/aws/lambda/${local.bot}"
  bot_function  = "arn:aws:lambda:${var.aws_region}:${local.account_id}:function:${local.bot}"
  bot_table     = "arn:aws:dynamodb:${var.aws_region}:${local.account_id}:table/${var.name}-bot-state"
  # the alerts of the bots (infra/bot.tf), and its index of the alerts due
  bot_alerts_table = "arn:aws:dynamodb:${var.aws_region}:${local.account_id}:table/${var.name}-bot-alerts"
  # Problems reported from the views and the web chat (infra/reports.tf): personal data, the deploy and plan roles
  # manage the bucket, not its objects
  reports_bucket = "arn:aws:s3:::${var.name}-reports-${local.account_id}"
  github_oidc_provider_arn = (
    var.create_github_oidc_provider
    ? aws_iam_openid_connect_provider.github[0].arn
    : data.aws_iam_openid_connect_provider.github[0].arn
  )
}

# ─── State bucket ─────────────────────────────────────────────────────────────

resource "aws_s3_bucket" "tfstate" {
  bucket = "${var.name}-tfstate-${local.account_id}"
}

resource "aws_s3_bucket_versioning" "tfstate" {
  bucket = aws_s3_bucket.tfstate.id
  versioning_configuration {
    status = "Enabled"
  }
}

resource "aws_s3_bucket_server_side_encryption_configuration" "tfstate" {
  bucket = aws_s3_bucket.tfstate.id
  rule {
    apply_server_side_encryption_by_default {
      sse_algorithm = "AES256"
    }
  }
}

resource "aws_s3_bucket_public_access_block" "tfstate" {
  bucket                  = aws_s3_bucket.tfstate.id
  block_public_acls       = true
  block_public_policy     = true
  ignore_public_acls      = true
  restrict_public_buckets = true
}

data "aws_iam_policy_document" "tfstate" {
  statement {
    sid       = "HttpsOnly"
    effect    = "Deny"
    actions   = ["s3:*"]
    resources = [aws_s3_bucket.tfstate.arn, "${aws_s3_bucket.tfstate.arn}/*"]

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

resource "aws_s3_bucket_policy" "tfstate" {
  bucket     = aws_s3_bucket.tfstate.id
  policy     = data.aws_iam_policy_document.tfstate.json
  depends_on = [aws_s3_bucket_public_access_block.tfstate]
}

# Fingerprint of this configuration as applied, read by the deploys (deploy-lambda.yml, scripts/bootstrap-fingerprint.sh,
# which computes it the same way): a change of bootstrap/ not applied fails the plans and the deploys, rather than a
# permission denied in the middle of an apply or at run time
locals {
  bootstrap_fingerprint = sha256(join("", [
    for file in sort(fileset(path.module, "*.tf")) : "${filesha256("${path.module}/${file}")}  ${file}\n"
  ]))
}

resource "aws_s3_object" "bootstrap_fingerprint" {
  bucket       = aws_s3_bucket.tfstate.id
  key          = "bootstrap.sha256"
  content      = local.bootstrap_fingerprint
  content_type = "text/plain"
}

# ─── GitHub Actions OIDC ──────────────────────────────────────────────────────

resource "aws_iam_openid_connect_provider" "github" {
  count          = var.create_github_oidc_provider ? 1 : 0
  url            = "https://token.actions.githubusercontent.com"
  client_id_list = ["sts.amazonaws.com"]

  # an apply without create_github_oidc_provider=true would delete it, and with it every GitHub Actions deploy
  lifecycle {
    prevent_destroy = true
  }
}

data "aws_iam_openid_connect_provider" "github" {
  count = var.create_github_oidc_provider ? 0 : 1
  url   = "https://token.actions.githubusercontent.com"
}

# Only the `production` environment (deploy, restricted to main by a deployment branch policy) may assume the deploy
# role; pull requests (terraform plan) assume the read-only plan role
data "aws_iam_policy_document" "deploy_assume_role" {
  statement {
    effect  = "Allow"
    actions = ["sts:AssumeRoleWithWebIdentity"]

    principals {
      type        = "Federated"
      identifiers = [local.github_oidc_provider_arn]
    }

    condition {
      test     = "StringEquals"
      variable = "token.actions.githubusercontent.com:aud"
      values   = ["sts.amazonaws.com"]
    }

    condition {
      test     = "StringEquals"
      variable = "token.actions.githubusercontent.com:sub"
      values   = ["${local.github_sub}:environment:production"]
    }
  }
}

resource "aws_iam_role" "deploy" {
  name               = "github-actions-deploy-${var.name}"
  description        = "GitHub Actions deploy role of ${var.github_repo}"
  assume_role_policy = data.aws_iam_policy_document.deploy_assume_role.json
}

# The most the Lambda role can do, whatever the deploy role attaches to it. The deploy role can change the policies of
# this role and the code of the function: without this boundary, it could give itself any permission through them.
# Add here any AWS service that the Lambda starts to use.
data "aws_iam_policy_document" "lambda_boundary" {
  statement {
    sid     = "Logs"
    actions = ["logs:CreateLogGroup", "logs:CreateLogStream", "logs:PutLogEvents"]
    resources = [
      "arn:aws:logs:${var.aws_region}:${local.account_id}:log-group:/aws/lambda/${var.name}",
      "arn:aws:logs:${var.aws_region}:${local.account_id}:log-group:/aws/lambda/${var.name}:*",
    ]
  }

  statement {
    sid     = "CacheTables"
    actions = ["dynamodb:GetItem", "dynamodb:PutItem"]
    resources = [
      "arn:aws:dynamodb:${var.aws_region}:${local.account_id}:table/${var.name}-city-stations",
      "arn:aws:dynamodb:${var.aws_region}:${local.account_id}:table/${var.name}-response-cache",
    ]
  }

  # the real time of the SNCF train by train, written by the refresh of the feeds
  statement {
    sid       = "ReadSncfTrains"
    actions   = ["dynamodb:BatchGetItem", "dynamodb:GetItem"]
    resources = ["arn:aws:dynamodb:${var.aws_region}:${local.account_id}:table/${var.name}-sncf-trains"]
  }

  # the problems reported (reports/), the unexpected errors (errors/)
  statement {
    sid       = "WriteReports"
    actions   = ["s3:PutObject"]
    resources = ["${local.reports_bucket}/reports/*", "${local.reports_bucket}/errors/*"]
  }
}

resource "aws_iam_policy" "lambda_boundary" {
  name        = "${var.name}-lambda-boundary"
  description = "Permissions boundary of the ${var.name} Lambda role"
  policy      = data.aws_iam_policy_document.lambda_boundary.json
}

# The most the role of the kill switch can do: throttle the MCP function, and write its logs
data "aws_iam_policy_document" "kill_switch_boundary" {
  statement {
    sid       = "ThrottleFunctions"
    actions   = ["lambda:PutFunctionConcurrency"]
    resources = ["arn:aws:lambda:${var.aws_region}:${local.account_id}:function:${var.name}", local.feeds_function, local.bot_function]
  }

  statement {
    sid       = "Logs"
    actions   = ["logs:CreateLogStream", "logs:PutLogEvents"]
    resources = ["${local.kill_switch_log}:*"]
  }
}

# The most the role of the refresh of the feeds can do: write the trains, read back the state of the trains written of
# each feed, its logs and its error reports
data "aws_iam_policy_document" "feeds_boundary" {
  statement {
    sid       = "WriteSncfTrains"
    actions   = ["dynamodb:UpdateItem", "dynamodb:GetItem"]
    resources = ["arn:aws:dynamodb:${var.aws_region}:${local.account_id}:table/${var.name}-sncf-trains"]
  }

  statement {
    sid       = "Logs"
    actions   = ["logs:CreateLogStream", "logs:PutLogEvents"]
    resources = ["${local.feeds_log}:*"]
  }

  # its unexpected errors (infra/reports.tf)
  statement {
    sid       = "WriteErrors"
    actions   = ["s3:PutObject"]
    resources = ["${local.reports_bucket}/errors/*"]
  }
}

resource "aws_iam_policy" "feeds_boundary" {
  name        = "${local.feeds}-boundary"
  description = "Permissions boundary of the ${var.name} feeds refresh role"
  policy      = data.aws_iam_policy_document.feeds_boundary.json
}

# The most the role of EventBridge Scheduler can do: run the refresh of the feeds
data "aws_iam_policy_document" "feeds_scheduler_boundary" {
  statement {
    sid       = "InvokeFeeds"
    actions   = ["lambda:InvokeFunction"]
    resources = [local.feeds_function]
  }
}

resource "aws_iam_policy" "feeds_scheduler_boundary" {
  name        = "${local.feeds_scheduler}-boundary"
  description = "Permissions boundary of the ${var.name} feeds scheduler role"
  policy      = data.aws_iam_policy_document.feeds_scheduler_boundary.json
}

# The most the role of the Mastodon bots can do: the tools (the caches of the MCP function), their state, their
# configurations (SSM SecureString of the AWS managed key, decrypted through SSM), its logs and its error reports
data "aws_iam_policy_document" "bot_boundary" {
  statement {
    sid     = "CacheTables"
    actions = ["dynamodb:GetItem", "dynamodb:PutItem"]
    resources = [
      "arn:aws:dynamodb:${var.aws_region}:${local.account_id}:table/${var.name}-city-stations",
      "arn:aws:dynamodb:${var.aws_region}:${local.account_id}:table/${var.name}-response-cache",
    ]
  }

  statement {
    sid       = "ReadSncfTrains"
    actions   = ["dynamodb:BatchGetItem", "dynamodb:GetItem"]
    resources = ["arn:aws:dynamodb:${var.aws_region}:${local.account_id}:table/${var.name}-sncf-trains"]
  }

  statement {
    sid       = "BotState"
    actions   = ["dynamodb:GetItem", "dynamodb:PutItem", "dynamodb:UpdateItem", "dynamodb:DeleteItem"]
    resources = [local.bot_table]
  }

  statement {
    sid       = "BotAlerts"
    actions   = ["dynamodb:PutItem", "dynamodb:DeleteItem"]
    resources = [local.bot_alerts_table]
  }

  statement {
    sid       = "QueryBotAlerts"
    actions   = ["dynamodb:Query"]
    resources = [local.bot_alerts_table, "${local.bot_alerts_table}/index/due"]
  }

  statement {
    sid       = "BotConfigurations"
    actions   = ["ssm:GetParameter"]
    resources = ["arn:aws:ssm:${var.aws_region}:${local.account_id}:parameter/${var.name}/bot/*"]
  }

  # the configurations of the bots installed in self-service (infra/bot.tf): ids s-<random> only
  statement {
    sid       = "WriteSelfServiceBotConfigurations"
    actions   = ["ssm:PutParameter", "ssm:DeleteParameter"]
    resources = ["arn:aws:ssm:${var.aws_region}:${local.account_id}:parameter/${var.name}/bot/s-*"]
  }

  statement {
    sid     = "ListBotConfigurations"
    actions = ["ssm:GetParametersByPath"]
    resources = [
      "arn:aws:ssm:${var.aws_region}:${local.account_id}:parameter/${var.name}/bot",
      "arn:aws:ssm:${var.aws_region}:${local.account_id}:parameter/${var.name}/bot/*",
    ]
  }

  statement {
    sid       = "Logs"
    actions   = ["logs:CreateLogStream", "logs:PutLogEvents"]
    resources = ["${local.bot_log}:*"]
  }

  # its unexpected errors (infra/reports.tf)
  statement {
    sid       = "WriteErrors"
    actions   = ["s3:PutObject"]
    resources = ["${local.reports_bucket}/errors/*"]
  }
}

resource "aws_iam_policy" "bot_boundary" {
  name        = "${local.bot}-boundary"
  description = "Permissions boundary of the ${var.name} Mastodon bots role"
  policy      = data.aws_iam_policy_document.bot_boundary.json
}

# The most the role of EventBridge Scheduler can do: run the sweep of the bots
data "aws_iam_policy_document" "bot_scheduler_boundary" {
  statement {
    sid       = "InvokeBot"
    actions   = ["lambda:InvokeFunction"]
    resources = [local.bot_function]
  }
}

resource "aws_iam_policy" "bot_scheduler_boundary" {
  name        = "${local.bot_scheduler}-boundary"
  description = "Permissions boundary of the ${var.name} Mastodon bots scheduler role"
  policy      = data.aws_iam_policy_document.bot_scheduler_boundary.json
}

resource "aws_iam_policy" "kill_switch_boundary" {
  name        = "${local.kill_switch}-boundary"
  description = "Permissions boundary of the ${var.name} kill switch role"
  policy      = data.aws_iam_policy_document.kill_switch_boundary.json
}

# Permissions of the Terraform of infra/, limited to the resources named after var.name
data "aws_iam_policy_document" "deploy" {
  statement {
    sid       = "State"
    actions   = ["s3:ListBucket"]
    resources = [aws_s3_bucket.tfstate.arn]
  }

  statement {
    sid       = "StateObjects"
    actions   = ["s3:GetObject", "s3:PutObject", "s3:DeleteObject"]
    resources = ["${aws_s3_bucket.tfstate.arn}/*"]
  }

  statement {
    sid     = "Lambda"
    actions = ["lambda:*"]
    resources = [
      "arn:aws:lambda:${var.aws_region}:${local.account_id}:function:${var.name}",
      "arn:aws:lambda:${var.aws_region}:${local.account_id}:function:${local.kill_switch}",
      local.feeds_function,
      local.bot_function,
    ]
  }

  statement {
    sid = "LambdaRole"
    actions = [
      "iam:DeleteRole",
      "iam:GetRole",
      "iam:TagRole",
      "iam:UntagRole",
      "iam:UpdateAssumeRolePolicy",
      "iam:AttachRolePolicy",
      "iam:DetachRolePolicy",
      "iam:ListAttachedRolePolicies",
      "iam:ListRolePolicies",
      "iam:ListInstanceProfilesForRole",
      "iam:PutRolePolicy",
      "iam:GetRolePolicy",
      "iam:DeleteRolePolicy",
    ]
    resources = [
      "arn:aws:iam::${local.account_id}:role/${var.name}-lambda",
      "arn:aws:iam::${local.account_id}:role/${local.kill_switch}",
      "arn:aws:iam::${local.account_id}:role/${local.feeds}",
      "arn:aws:iam::${local.account_id}:role/${local.feeds_scheduler}",
      "arn:aws:iam::${local.account_id}:role/${local.bot}",
      "arn:aws:iam::${local.account_id}:role/${local.bot_scheduler}",
    ]
  }

  # The role can only be created with its boundary, and the boundary cannot be replaced or removed
  statement {
    sid       = "LambdaRoleBoundary"
    actions   = ["iam:CreateRole", "iam:PutRolePermissionsBoundary"]
    resources = ["arn:aws:iam::${local.account_id}:role/${var.name}-lambda"]

    condition {
      test     = "StringEquals"
      variable = "iam:PermissionsBoundary"
      values   = [aws_iam_policy.lambda_boundary.arn]
    }
  }

  statement {
    sid       = "KillSwitchRoleBoundary"
    actions   = ["iam:CreateRole", "iam:PutRolePermissionsBoundary"]
    resources = ["arn:aws:iam::${local.account_id}:role/${local.kill_switch}"]

    condition {
      test     = "StringEquals"
      variable = "iam:PermissionsBoundary"
      values   = [aws_iam_policy.kill_switch_boundary.arn]
    }
  }

  statement {
    sid       = "FeedsRoleBoundary"
    actions   = ["iam:CreateRole", "iam:PutRolePermissionsBoundary"]
    resources = ["arn:aws:iam::${local.account_id}:role/${local.feeds}"]

    condition {
      test     = "StringEquals"
      variable = "iam:PermissionsBoundary"
      values   = [aws_iam_policy.feeds_boundary.arn]
    }
  }

  statement {
    sid       = "FeedsSchedulerRoleBoundary"
    actions   = ["iam:CreateRole", "iam:PutRolePermissionsBoundary"]
    resources = ["arn:aws:iam::${local.account_id}:role/${local.feeds_scheduler}"]

    condition {
      test     = "StringEquals"
      variable = "iam:PermissionsBoundary"
      values   = [aws_iam_policy.feeds_scheduler_boundary.arn]
    }
  }

  statement {
    sid       = "BotRoleBoundary"
    actions   = ["iam:CreateRole", "iam:PutRolePermissionsBoundary"]
    resources = ["arn:aws:iam::${local.account_id}:role/${local.bot}"]

    condition {
      test     = "StringEquals"
      variable = "iam:PermissionsBoundary"
      values   = [aws_iam_policy.bot_boundary.arn]
    }
  }

  statement {
    sid       = "BotSchedulerRoleBoundary"
    actions   = ["iam:CreateRole", "iam:PutRolePermissionsBoundary"]
    resources = ["arn:aws:iam::${local.account_id}:role/${local.bot_scheduler}"]

    condition {
      test     = "StringEquals"
      variable = "iam:PermissionsBoundary"
      values   = [aws_iam_policy.bot_scheduler_boundary.arn]
    }
  }

  # Stations of the journeys between cities, responses of MOTIS shared by the instances, trains of the SNCF, state of the
  # Mastodon bots
  statement {
    sid = "CacheTablesManagement"
    actions = [
      "dynamodb:CreateTable",
      "dynamodb:DeleteTable",
      "dynamodb:DescribeTable",
      "dynamodb:UpdateTable",
      "dynamodb:DescribeTimeToLive",
      "dynamodb:UpdateTimeToLive",
      "dynamodb:DescribeContinuousBackups",
      "dynamodb:TagResource",
      "dynamodb:UntagResource",
      "dynamodb:ListTagsOfResource",
    ]
    resources = [
      "arn:aws:dynamodb:${var.aws_region}:${local.account_id}:table/${var.name}-city-stations",
      "arn:aws:dynamodb:${var.aws_region}:${local.account_id}:table/${var.name}-response-cache",
      "arn:aws:dynamodb:${var.aws_region}:${local.account_id}:table/${var.name}-sncf-trains",
      local.bot_table,
      local.bot_alerts_table,
    ]
  }

  statement {
    sid     = "PassLambdaRole"
    actions = ["iam:PassRole"]
    resources = [
      "arn:aws:iam::${local.account_id}:role/${var.name}-lambda",
      "arn:aws:iam::${local.account_id}:role/${local.kill_switch}",
      "arn:aws:iam::${local.account_id}:role/${local.feeds}",
      "arn:aws:iam::${local.account_id}:role/${local.bot}",
    ]
    condition {
      test     = "StringEquals"
      variable = "iam:PassedToService"
      values   = ["lambda.amazonaws.com"]
    }
  }

  statement {
    sid       = "PassFeedsSchedulerRole"
    actions   = ["iam:PassRole"]
    resources = ["arn:aws:iam::${local.account_id}:role/${local.feeds_scheduler}", "arn:aws:iam::${local.account_id}:role/${local.bot_scheduler}"]
    condition {
      test     = "StringEquals"
      variable = "iam:PassedToService"
      values   = ["scheduler.amazonaws.com"]
    }
  }

  # Schedules of the refresh of the feeds (default group)
  statement {
    sid     = "FeedsSchedules"
    actions = ["scheduler:CreateSchedule", "scheduler:UpdateSchedule", "scheduler:DeleteSchedule", "scheduler:GetSchedule"]
    resources = [
      "arn:aws:scheduler:${var.aws_region}:${local.account_id}:schedule/default/${local.feeds}-*",
      "arn:aws:scheduler:${var.aws_region}:${local.account_id}:schedule/default/${local.bot}-*",
    ]
  }

  # the bucket only (its ARN), not the reports (its objects)
  statement {
    sid       = "ReportsBucket"
    actions   = ["s3:*"]
    resources = [local.reports_bucket]
  }

  statement {
    sid = "Logs"
    actions = [
      "logs:CreateLogGroup",
      "logs:DeleteLogGroup",
      "logs:PutRetentionPolicy",
      "logs:DeleteRetentionPolicy",
      "logs:ListTagsForResource",
      "logs:TagResource",
      "logs:UntagResource",
      # abuse alarms (alerts.tf)
      "logs:PutMetricFilter",
      "logs:DeleteMetricFilter",
    ]
    resources = [
      "arn:aws:logs:${var.aws_region}:${local.account_id}:log-group:/aws/lambda/${var.name}",
      "arn:aws:logs:${var.aws_region}:${local.account_id}:log-group:/aws/lambda/${var.name}:*",
      local.kill_switch_log,
      "${local.kill_switch_log}:*",
      local.feeds_log,
      "${local.feeds_log}:*",
      local.bot_log,
      "${local.bot_log}:*",
    ]
  }

  # Describe* cannot be limited to a resource
  statement {
    sid       = "LogsDescribe"
    actions   = ["logs:DescribeLogGroups", "logs:DescribeMetricFilters"]
    resources = ["*"]
  }

  # Abuse alarms (alerts.tf)
  statement {
    sid = "AbuseAlarms"
    actions = [
      "cloudwatch:PutMetricAlarm",
      "cloudwatch:DeleteAlarms",
      "cloudwatch:ListTagsForResource",
      "cloudwatch:TagResource",
      "cloudwatch:UntagResource",
    ]
    resources = ["arn:aws:cloudwatch:${var.aws_region}:${local.account_id}:alarm:${var.name}-*"]
  }

  statement {
    sid       = "AlarmsDescribe"
    actions   = ["cloudwatch:DescribeAlarms"]
    resources = ["*"]
  }

  # The boundaries of the roles, read by the check of the plan (infra/scripts/check_boundaries.py)
  statement {
    sid     = "Boundaries"
    actions = ["iam:GetPolicy", "iam:GetPolicyVersion"]
    resources = [
      aws_iam_policy.lambda_boundary.arn,
      aws_iam_policy.kill_switch_boundary.arn,
      aws_iam_policy.feeds_boundary.arn,
      aws_iam_policy.feeds_scheduler_boundary.arn,
      aws_iam_policy.bot_boundary.arn,
      aws_iam_policy.bot_scheduler_boundary.arn,
    ]
  }

  # Dashboard of the Lambda (dashboard.tf): a global ARN, without region
  statement {
    sid       = "Dashboard"
    actions   = ["cloudwatch:PutDashboard", "cloudwatch:GetDashboard", "cloudwatch:DeleteDashboards"]
    resources = ["arn:aws:cloudwatch::${local.account_id}:dashboard/${var.name}"]
  }

  # Budget and its SNS topic (kill switch), topic of the abuse alarms. Subscription ARNs: <topic ARN>:<id>
  statement {
    sid = "BudgetTopic"
    actions = [
      "sns:CreateTopic",
      "sns:DeleteTopic",
      "sns:GetTopicAttributes",
      "sns:SetTopicAttributes",
      "sns:Subscribe",
      "sns:Unsubscribe",
      "sns:GetSubscriptionAttributes",
      "sns:SetSubscriptionAttributes",
      "sns:ListSubscriptionsByTopic",
      "sns:TagResource",
      "sns:UntagResource",
      "sns:ListTagsForResource",
    ]
    resources = [
      "arn:aws:sns:${var.aws_region}:${local.account_id}:${var.name}-budget",
      "arn:aws:sns:${var.aws_region}:${local.account_id}:${var.name}-budget:*",
      "arn:aws:sns:${var.aws_region}:${local.account_id}:${var.name}-alerts",
      "arn:aws:sns:${var.aws_region}:${local.account_id}:${var.name}-alerts:*",
    ]
  }

  statement {
    sid = "Budget"
    actions = [
      "budgets:ViewBudget",
      "budgets:ModifyBudget",
      "budgets:TagResource",
      "budgets:UntagResource",
      "budgets:ListTagsForResource",
    ]
    resources = ["arn:aws:budgets::${local.account_id}:budget/${var.name}"]
  }

  # Web chat: bucket (Terraform, and the file upload of the workflow)
  statement {
    sid     = "WebBucket"
    actions = ["s3:*"]
    resources = [
      "arn:aws:s3:::${var.name}-web-${local.account_id}",
      "arn:aws:s3:::${var.name}-web-${local.account_id}/*",
    ]
  }

  # Web chat: distributions, origin access control, function, response headers policy, invalidations. Their ids are
  # generated at creation: they cannot be limited to names.
  statement {
    sid       = "WebCloudFront"
    actions   = ["cloudfront:*"]
    resources = ["*"]
  }

  # Custom domain certificate (us-east-1): its id is generated at creation
  statement {
    sid       = "WebCertificate"
    actions   = ["acm:*"]
    resources = ["*"]
  }
}

resource "aws_iam_role_policy" "deploy" {
  name   = "deploy"
  role   = aws_iam_role.deploy.id
  policy = data.aws_iam_policy_document.deploy.json
}

# Pull requests of the repository: terraform plan only. A pull request branch can change the workflow, so this role
# cannot write anything (state lock included: the plan runs with -lock=false)
data "aws_iam_policy_document" "plan_assume_role" {
  statement {
    effect  = "Allow"
    actions = ["sts:AssumeRoleWithWebIdentity"]

    principals {
      type        = "Federated"
      identifiers = [local.github_oidc_provider_arn]
    }

    condition {
      test     = "StringEquals"
      variable = "token.actions.githubusercontent.com:aud"
      values   = ["sts.amazonaws.com"]
    }

    condition {
      test     = "StringEquals"
      variable = "token.actions.githubusercontent.com:sub"
      values   = ["${local.github_sub}:pull_request"]
    }
  }
}

resource "aws_iam_role" "plan" {
  name               = "github-actions-plan-${var.name}"
  description        = "GitHub Actions read-only (terraform plan) role of ${var.github_repo}"
  assume_role_policy = data.aws_iam_policy_document.plan_assume_role.json
}

# Read access to the state and to the resources of infra/
data "aws_iam_policy_document" "plan" {
  statement {
    sid       = "State"
    actions   = ["s3:ListBucket"]
    resources = [aws_s3_bucket.tfstate.arn]
  }

  statement {
    sid       = "StateObjects"
    actions   = ["s3:GetObject"]
    resources = ["${aws_s3_bucket.tfstate.arn}/*"]
  }

  statement {
    sid     = "Lambda"
    actions = ["lambda:Get*", "lambda:List*"]
    resources = [
      "arn:aws:lambda:${var.aws_region}:${local.account_id}:function:${var.name}",
      "arn:aws:lambda:${var.aws_region}:${local.account_id}:function:${local.kill_switch}",
      local.feeds_function,
      local.bot_function,
    ]
  }

  statement {
    sid = "LambdaRole"
    actions = [
      "iam:GetRole",
      "iam:GetRolePolicy",
      "iam:ListAttachedRolePolicies",
      "iam:ListRolePolicies",
    ]
    resources = [
      "arn:aws:iam::${local.account_id}:role/${var.name}-lambda",
      "arn:aws:iam::${local.account_id}:role/${local.kill_switch}",
      "arn:aws:iam::${local.account_id}:role/${local.feeds}",
      "arn:aws:iam::${local.account_id}:role/${local.feeds_scheduler}",
      "arn:aws:iam::${local.account_id}:role/${local.bot}",
      "arn:aws:iam::${local.account_id}:role/${local.bot_scheduler}",
    ]
  }

  statement {
    sid     = "FeedsSchedules"
    actions = ["scheduler:GetSchedule"]
    resources = [
      "arn:aws:scheduler:${var.aws_region}:${local.account_id}:schedule/default/${local.feeds}-*",
      "arn:aws:scheduler:${var.aws_region}:${local.account_id}:schedule/default/${local.bot}-*",
    ]
  }

  # the configuration of the bucket (ListBucket: its HeadBucket), not the reports (s3:GetObject applies to the objects)
  statement {
    sid       = "ReportsBucket"
    actions   = ["s3:Get*", "s3:ListBucket"]
    resources = [local.reports_bucket]
  }

  statement {
    sid = "BudgetTopic"
    actions = [
      "sns:GetTopicAttributes",
      "sns:GetSubscriptionAttributes",
      "sns:ListSubscriptionsByTopic",
      "sns:ListTagsForResource",
    ]
    resources = [
      "arn:aws:sns:${var.aws_region}:${local.account_id}:${var.name}-budget",
      "arn:aws:sns:${var.aws_region}:${local.account_id}:${var.name}-budget:*",
      "arn:aws:sns:${var.aws_region}:${local.account_id}:${var.name}-alerts",
      "arn:aws:sns:${var.aws_region}:${local.account_id}:${var.name}-alerts:*",
    ]
  }

  statement {
    sid       = "Budget"
    actions   = ["budgets:ViewBudget", "budgets:ListTagsForResource"]
    resources = ["arn:aws:budgets::${local.account_id}:budget/${var.name}"]
  }

  statement {
    sid = "CityStationsTable"
    actions = [
      "dynamodb:DescribeTable",
      "dynamodb:DescribeTimeToLive",
      "dynamodb:DescribeContinuousBackups",
      "dynamodb:ListTagsOfResource",
    ]
    resources = [
      "arn:aws:dynamodb:${var.aws_region}:${local.account_id}:table/${var.name}-city-stations",
      "arn:aws:dynamodb:${var.aws_region}:${local.account_id}:table/${var.name}-response-cache",
      "arn:aws:dynamodb:${var.aws_region}:${local.account_id}:table/${var.name}-sncf-trains",
      local.bot_table,
      local.bot_alerts_table,
    ]
  }

  statement {
    sid     = "Logs"
    actions = ["logs:ListTagsForResource"]
    resources = [
      "arn:aws:logs:${var.aws_region}:${local.account_id}:log-group:/aws/lambda/${var.name}",
      "arn:aws:logs:${var.aws_region}:${local.account_id}:log-group:/aws/lambda/${var.name}:*",
      local.kill_switch_log,
      "${local.kill_switch_log}:*",
      local.feeds_log,
      "${local.feeds_log}:*",
      local.bot_log,
      "${local.bot_log}:*",
    ]
  }

  # Describe* cannot be limited to a resource
  statement {
    sid       = "LogsDescribe"
    actions   = ["logs:DescribeLogGroups", "logs:DescribeMetricFilters"]
    resources = ["*"]
  }

  statement {
    sid       = "AbuseAlarms"
    actions   = ["cloudwatch:ListTagsForResource"]
    resources = ["arn:aws:cloudwatch:${var.aws_region}:${local.account_id}:alarm:${var.name}-*"]
  }

  statement {
    sid       = "AlarmsDescribe"
    actions   = ["cloudwatch:DescribeAlarms"]
    resources = ["*"]
  }

  # The boundaries of the roles, read by the check of the plan (infra/scripts/check_boundaries.py)
  statement {
    sid     = "Boundaries"
    actions = ["iam:GetPolicy", "iam:GetPolicyVersion"]
    resources = [
      aws_iam_policy.lambda_boundary.arn,
      aws_iam_policy.kill_switch_boundary.arn,
      aws_iam_policy.feeds_boundary.arn,
      aws_iam_policy.feeds_scheduler_boundary.arn,
      aws_iam_policy.bot_boundary.arn,
      aws_iam_policy.bot_scheduler_boundary.arn,
    ]
  }

  statement {
    sid       = "Dashboard"
    actions   = ["cloudwatch:GetDashboard"]
    resources = ["arn:aws:cloudwatch::${local.account_id}:dashboard/${var.name}"]
  }

  statement {
    sid     = "WebBucket"
    actions = ["s3:Get*", "s3:List*"]
    resources = [
      "arn:aws:s3:::${var.name}-web-${local.account_id}",
      "arn:aws:s3:::${var.name}-web-${local.account_id}/*",
    ]
  }

  # Ids generated at creation: they cannot be limited to names
  statement {
    sid       = "WebCloudFront"
    actions   = ["cloudfront:Get*", "cloudfront:List*", "cloudfront:Describe*"]
    resources = ["*"]
  }

  statement {
    sid       = "WebCertificate"
    actions   = ["acm:Describe*", "acm:Get*", "acm:List*"]
    resources = ["*"]
  }
}

resource "aws_iam_role_policy" "plan" {
  name   = "plan"
  role   = aws_iam_role.plan.id
  policy = data.aws_iam_policy_document.plan.json
}

# ─── Outputs ──────────────────────────────────────────────────────────────────

output "state_bucket" {
  description = "Bucket of backend.hcl, and of the GitHub variable TF_STATE_BUCKET."
  value       = aws_s3_bucket.tfstate.id
}

output "deploy_role_arn" {
  description = "Role of the GitHub secret AWS_ROLE_ARN."
  value       = aws_iam_role.deploy.arn
}

output "plan_role_arn" {
  description = "Role of the GitHub secret AWS_PLAN_ROLE_ARN."
  value       = aws_iam_role.plan.arn
}
