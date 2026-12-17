# Problems reported from the views and the web chat (tool report_problem, ReportTools.kt): one JSON object per report,
# reports/yyyy/MM/dd/<id>.json, and its image next to it (<id>.jpg, png or webp) if any, written by the MCP function, deleted after a year (privacy policies of web/public);
# and the unexpected errors of the functions and of the views (ErrorReports.kt), as reports without image, under
# errors/, deleted after 14 days. The
# maintainer is told by the problem-report alarm (alerts.tf), and reads the reports with the AWS console or CLI.
# Personal data (what the users write, their e-mail address if they give one): the deploy and plan roles manage the
# bucket, not its objects (bootstrap/), and Terraform does not empty it when destroyed.
# The roles are created with the boundaries of bootstrap/ (apply it first).

locals {
  reports_retention_days = 365
  # the unexpected errors (ErrorReports.kt): as the technical errors of the logs (privacy policies of web/public)
  errors_retention_days = 14
}

resource "aws_s3_bucket" "reports" {
  bucket = "${var.name}-reports-${data.aws_caller_identity.current.account_id}"
}

resource "aws_s3_bucket_public_access_block" "reports" {
  bucket                  = aws_s3_bucket.reports.id
  block_public_acls       = true
  block_public_policy     = true
  ignore_public_acls      = true
  restrict_public_buckets = true
}

data "aws_iam_policy_document" "reports_bucket" {
  statement {
    sid       = "HttpsOnly"
    effect    = "Deny"
    actions   = ["s3:*"]
    resources = [aws_s3_bucket.reports.arn, "${aws_s3_bucket.reports.arn}/*"]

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

resource "aws_s3_bucket_policy" "reports" {
  bucket     = aws_s3_bucket.reports.id
  policy     = data.aws_iam_policy_document.reports_bucket.json
  depends_on = [aws_s3_bucket_public_access_block.reports]
}

resource "aws_s3_bucket_server_side_encryption_configuration" "reports" {
  bucket = aws_s3_bucket.reports.id
  rule {
    apply_server_side_encryption_by_default {
      sse_algorithm = "AES256"
    }
  }
}

resource "aws_s3_bucket_lifecycle_configuration" "reports" {
  bucket = aws_s3_bucket.reports.id
  rule {
    id     = "expire"
    status = "Enabled"
    filter {
      prefix = "reports/"
    }
    expiration {
      days = local.reports_retention_days
    }
  }
  rule {
    id     = "expire-errors"
    status = "Enabled"
    filter {
      prefix = "errors/"
    }
    expiration {
      days = local.errors_retention_days
    }
  }
}

# The functions only write the reports: the MCP function the problems reported (reports/) and the errors of the views
# and its own (errors/), the bots and the refresh of the feeds their errors (ErrorReports.kt)
data "aws_iam_policy_document" "reports_write" {
  statement {
    actions   = ["s3:PutObject"]
    resources = ["${aws_s3_bucket.reports.arn}/reports/*", "${aws_s3_bucket.reports.arn}/errors/*"]
  }
}

data "aws_iam_policy_document" "errors_write" {
  statement {
    actions   = ["s3:PutObject"]
    resources = ["${aws_s3_bucket.reports.arn}/errors/*"]
  }
}

resource "aws_iam_role_policy" "reports_write" {
  name   = "reports-write"
  role   = aws_iam_role.lambda.id
  policy = data.aws_iam_policy_document.reports_write.json
}

resource "aws_iam_role_policy" "feeds_errors_write" {
  name   = "errors-write"
  role   = aws_iam_role.feeds.id
  policy = data.aws_iam_policy_document.errors_write.json
}

resource "aws_iam_role_policy" "bot_errors_write" {
  count  = local.bot_count
  name   = "errors-write"
  role   = aws_iam_role.bot[0].id
  policy = data.aws_iam_policy_document.errors_write.json
}
