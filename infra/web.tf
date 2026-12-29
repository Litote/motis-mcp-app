# Web chat (web/): static files on S3, served by two CloudFront distributions:
#   - app:     the chat (index.html), with a strict CSP (the OpenRouter key of the user lives in this origin), and the
#              MCP endpoint (/mcp*, proxied to the Lambda function URL): one origin for the chat and its MCP server
#   - sandbox: sandbox.html, the outer frame of the MCP App views, on another origin so that a view cannot reach the
#              app; its CSP is built per view by a CloudFront Function (web/sandbox-csp.cjs)
# The files are uploaded by `make web` / CI (aws s3 sync); config.json is written here.

data "aws_caller_identity" "current" {}

locals {
  function_url_host = trimsuffix(trimprefix(aws_lambda_function_url.mcp.function_url, "https://"), "/")
  # the function of the bots, origin of their installation in self-service (bot.tf)
  bot_function_url_host = local.bot_self_service ? trimsuffix(trimprefix(aws_lambda_function_url.bot[0].function_url, "https://"), "/") : ""

  app_origin     = "https://${local.custom_domain ? var.domain_name : aws_cloudfront_distribution.app.domain_name}"
  sandbox_origin = "https://${local.custom_domain ? local.sandbox_domain : aws_cloudfront_distribution.sandbox.domain_name}"

  # CloudFront certificate: the custom domain one, or the default *.cloudfront.net one
  acm_certificate_arn = local.custom_domain ? aws_acm_certificate_validation.web[0].certificate_arn : null

  # Scripts of the app only (and the WebAssembly of the model in the browser); models (OpenRouter, or the files of the
  # model in the browser on Hugging Face) and MCP (same origin) called from the browser; views only in the sandbox frames
  app_csp = join("; ", [
    "default-src 'self'",
    "script-src 'self' 'wasm-unsafe-eval'",
    "style-src 'self' 'unsafe-inline'",
    "img-src 'self' data:",
    "connect-src 'self' https://openrouter.ai https://huggingface.co https://*.hf.co",
    "frame-src ${local.sandbox_origin}",
    "object-src 'none'",
    "base-uri 'none'",
    "frame-ancestors 'none'",
  ])

  # Pages of the views without an assistant (/v/<view>, core/…/render/ViewPages.kt): embeddable by any site, no model
  # called from them (the chat stays not embeddable)
  views_csp = join("; ", [
    "default-src 'self'",
    "script-src 'self'",
    "style-src 'self' 'unsafe-inline'",
    "img-src 'self' data:",
    "connect-src 'self'",
    "frame-src ${local.sandbox_origin}",
    "object-src 'none'",
    "base-uri 'none'",
    "frame-ancestors *",
  ])
}

# ─── Bucket ───────────────────────────────────────────────────────────────────

resource "aws_s3_bucket" "web" {
  bucket        = "${var.name}-web-${data.aws_caller_identity.current.account_id}"
  force_destroy = true
}

resource "aws_s3_bucket_public_access_block" "web" {
  bucket                  = aws_s3_bucket.web.id
  block_public_acls       = true
  block_public_policy     = true
  ignore_public_acls      = true
  restrict_public_buckets = true
}

resource "aws_s3_bucket_server_side_encryption_configuration" "web" {
  bucket = aws_s3_bucket.web.id
  rule {
    apply_server_side_encryption_by_default {
      sse_algorithm = "AES256"
    }
  }
}

# Runtime configuration of the app and of the sandbox (web/src/config.ts)
resource "aws_s3_object" "config" {
  bucket        = aws_s3_bucket.web.id
  key           = "config.json"
  content_type  = "application/json"
  cache_control = "no-cache"
  content = jsonencode(merge({
    mcpUrl      = "${local.app_origin}/mcp"
    sandboxUrl  = "${local.sandbox_origin}/sandbox.html"
    hostOrigins = [local.app_origin]
    legalPages  = var.legal_pages
    }, var.app_title != "" ? { title = var.app_title } : {},
    # the bots shown by the web app (web/src/viewer/BotHelp.tsx)
    length(var.mastodon_bot_accounts) > 0 ? {
      bot = merge(
        { accounts = var.mastodon_bot_accounts, requestsPerHour = var.mastodon_bot_requests_per_hour },
        var.mastodon_bot_replies_kept_days > 0 ? { repliesKeptDays = var.mastodon_bot_replies_kept_days } : {},
        # the alerts told by the help page
        local.bot_alerts ? { alerts = true } : {},
        # the page of the installation of the bot on one's own account (web/src/viewer/BotInstall.tsx)
        local.bot_self_service ? { selfService = { maxBots = var.mastodon_bot_self_service_max } } : {}
      )
    } : {}
  ))
}

# Read access for the two distributions only (origin access control)
data "aws_iam_policy_document" "web_bucket" {
  statement {
    actions   = ["s3:GetObject"]
    resources = ["${aws_s3_bucket.web.arn}/*"]
    principals {
      type        = "Service"
      identifiers = ["cloudfront.amazonaws.com"]
    }
    condition {
      test     = "StringEquals"
      variable = "AWS:SourceArn"
      values   = [aws_cloudfront_distribution.app.arn, aws_cloudfront_distribution.sandbox.arn]
    }
  }
  # A missing file answered 404 rather than 403 (AccessDenied): S3 tells the absence only to who may list the bucket.
  # The listing itself stays out of reach: the root is index.html (default_root_object) and the query strings
  # (list-type, prefix) are not forwarded to S3 by the cache policies; keep both if either changes
  statement {
    actions   = ["s3:ListBucket"]
    resources = [aws_s3_bucket.web.arn]
    principals {
      type        = "Service"
      identifiers = ["cloudfront.amazonaws.com"]
    }
    condition {
      test     = "StringEquals"
      variable = "AWS:SourceArn"
      values   = [aws_cloudfront_distribution.app.arn, aws_cloudfront_distribution.sandbox.arn]
    }
  }
}

resource "aws_s3_bucket_policy" "web" {
  bucket     = aws_s3_bucket.web.id
  policy     = data.aws_iam_policy_document.web_bucket.json
  depends_on = [aws_s3_bucket_public_access_block.web]
}

resource "aws_cloudfront_origin_access_control" "web" {
  name                              = "${var.name}-web"
  origin_access_control_origin_type = "s3"
  signing_behavior                  = "always"
  signing_protocol                  = "sigv4"
}

data "aws_cloudfront_cache_policy" "optimized" {
  name = "Managed-CachingOptimized"
}

data "aws_cloudfront_cache_policy" "disabled" {
  name = "Managed-CachingDisabled"
}

# Images of the results (/img/*): cached by their URL (the query string), for the time the Lambda gives in
# Cache-Control (a minute for the board of now, an hour for a fixed time). No header nor cookie in the key: without the
# `lang` argument, an image is in English
resource "aws_cloudfront_cache_policy" "images" {
  name        = "${var.name}-images"
  min_ttl     = 0
  default_ttl = 60
  max_ttl     = 86400

  parameters_in_cache_key_and_forwarded_to_origin {
    # the compression of the text alternatives by CloudFront (compress of the behavior); the PNG are not compressed
    enable_accept_encoding_brotli = true
    enable_accept_encoding_gzip   = true
    cookies_config {
      cookie_behavior = "none"
    }
    headers_config {
      header_behavior = "none"
    }
    query_strings_config {
      query_string_behavior = "all"
    }
  }
}

# Any site can read the images and their text alternatives (e.g. fetched by a page embedding a view)
data "aws_cloudfront_response_headers_policy" "simple_cors" {
  name = "Managed-SimpleCORS"
}

# A function URL rejects a Host header other than its own
data "aws_cloudfront_origin_request_policy" "all_viewer_except_host" {
  name = "Managed-AllViewerExceptHostHeader"
}

# ─── App distribution ─────────────────────────────────────────────────────────

resource "aws_cloudfront_response_headers_policy" "app" {
  name = "${var.name}-app"

  security_headers_config {
    content_security_policy {
      content_security_policy = local.app_csp
      override                = true
    }
    content_type_options {
      override = true
    }
    referrer_policy {
      referrer_policy = "strict-origin-when-cross-origin"
      override        = true
    }
    strict_transport_security {
      access_control_max_age_sec = 31536000
      include_subdomains         = false
      override                   = true
    }
  }
}

resource "aws_cloudfront_response_headers_policy" "views" {
  name = "${var.name}-views"

  security_headers_config {
    content_security_policy {
      content_security_policy = local.views_csp
      override                = true
    }
    content_type_options {
      override = true
    }
    referrer_policy {
      referrer_policy = "strict-origin-when-cross-origin"
      override        = true
    }
    strict_transport_security {
      access_control_max_age_sec = 31536000
      include_subdomains         = false
      override                   = true
    }
  }
}

# The public host of a page /v/<view> given to the Lambda (its links and link preview are absolute), whose origin request
# is sent to the host of the function URL
resource "aws_cloudfront_function" "forwarded_host" {
  name    = "${var.name}-forwarded-host"
  runtime = "cloudfront-js-2.0"
  comment = "Host of the request as x-forwarded-host"
  publish = true
  code    = <<-EOT
    function handler(event) {
      var request = event.request;
      request.headers["x-forwarded-host"] = { value: request.headers.host.value };
      return request;
    }
  EOT
}

resource "aws_cloudfront_distribution" "app" {
  enabled             = true
  comment             = "${var.name} web chat"
  default_root_object = "index.html"
  price_class         = var.web_price_class
  http_version        = "http2and3"
  aliases             = local.custom_domain ? [var.domain_name] : []

  origin {
    origin_id                = "web"
    domain_name              = aws_s3_bucket.web.bucket_regional_domain_name
    origin_access_control_id = aws_cloudfront_origin_access_control.web.id
  }

  origin {
    origin_id   = "mcp"
    domain_name = local.function_url_host
    custom_origin_config {
      http_port              = 80
      https_port             = 443
      origin_protocol_policy = "https-only"
      origin_ssl_protocols   = ["TLSv1.2"]
      # the Lambda timeout (var.timeout_seconds); 60 s is the CloudFront maximum without a quota increase
      origin_read_timeout = 60
    }
    # checked by the Lambda: the function URL called directly is rejected (main.tf)
    custom_header {
      name  = "x-origin-verify"
      value = random_password.origin_secret.result
    }
  }

  dynamic "origin" {
    for_each = local.bot_self_service ? [1] : []
    content {
      origin_id   = "bot"
      domain_name = local.bot_function_url_host
      custom_origin_config {
        http_port              = 80
        https_port             = 443
        origin_protocol_policy = "https-only"
        origin_ssl_protocols   = ["TLSv1.2"]
        origin_read_timeout    = 60
      }
      # checked by the function: the installation through CloudFront only (BotInstall)
      custom_header {
        name  = "x-origin-verify"
        value = random_password.origin_secret.result
      }
    }
  }

  default_cache_behavior {
    target_origin_id           = "web"
    viewer_protocol_policy     = "redirect-to-https"
    allowed_methods            = ["GET", "HEAD"]
    cached_methods             = ["GET", "HEAD"]
    compress                   = true
    cache_policy_id            = data.aws_cloudfront_cache_policy.optimized.id
    response_headers_policy_id = aws_cloudfront_response_headers_policy.app.id
  }

  # Glama connector claim (https://<domain>/mcp/.well-known/glama.json): a static file of the bucket, before /mcp*
  ordered_cache_behavior {
    path_pattern               = "/mcp/.well-known/*"
    target_origin_id           = "web"
    viewer_protocol_policy     = "redirect-to-https"
    allowed_methods            = ["GET", "HEAD"]
    cached_methods             = ["GET", "HEAD"]
    compress                   = true
    cache_policy_id            = data.aws_cloudfront_cache_policy.optimized.id
    response_headers_policy_id = aws_cloudfront_response_headers_policy.app.id
  }

  # MCP endpoint (/mcp and /mcp/<host>): not cached, every method, CORS answered by the function URL. The origin request
  # policy forwards CloudFront-Viewer-Address, the client of the rate limit of the Lambda
  ordered_cache_behavior {
    path_pattern             = "/mcp*"
    target_origin_id         = "mcp"
    viewer_protocol_policy   = "https-only"
    allowed_methods          = ["GET", "HEAD", "OPTIONS", "PUT", "POST", "PATCH", "DELETE"]
    cached_methods           = ["GET", "HEAD"]
    compress                 = true
    cache_policy_id          = data.aws_cloudfront_cache_policy.disabled.id
    origin_request_policy_id = data.aws_cloudfront_origin_request_policy.all_viewer_except_host.id
  }

  # Images of the results, made by the Lambda (/img/<view>.png and .txt): cached, see the cache policy. The origin
  # request policy forwards CloudFront-Viewer-Address, the client of the rate limit of the Lambda
  ordered_cache_behavior {
    path_pattern               = "/img/*"
    target_origin_id           = "mcp"
    viewer_protocol_policy     = "redirect-to-https"
    allowed_methods            = ["GET", "HEAD"]
    cached_methods             = ["GET", "HEAD"]
    compress                   = true
    cache_policy_id            = aws_cloudfront_cache_policy.images.id
    origin_request_policy_id   = data.aws_cloudfront_origin_request_policy.all_viewer_except_host.id
    response_headers_policy_id = data.aws_cloudfront_response_headers_policy.simple_cors.id
  }

  # Installation of the bots in self-service (/bot/install, its form, and /bot/install/callback, the return of the
  # Mastodon servers): not cached, the function of the bots. The origin request policy forwards CloudFront-Viewer-Address,
  # the client of its rate limit
  dynamic "ordered_cache_behavior" {
    for_each = local.bot_self_service ? [1] : []
    content {
      path_pattern             = "/bot/install*"
      target_origin_id         = "bot"
      viewer_protocol_policy   = "https-only"
      allowed_methods          = ["GET", "HEAD", "OPTIONS", "PUT", "POST", "PATCH", "DELETE"]
      cached_methods           = ["GET", "HEAD"]
      compress                 = true
      cache_policy_id          = data.aws_cloudfront_cache_policy.disabled.id
      origin_request_policy_id = data.aws_cloudfront_origin_request_policy.all_viewer_except_host.id
    }
  }

  # Pages of the views without an assistant (/v/<view>), written by the Lambda with their link preview: cached like the
  # images (by query string, a minute), embeddable by any site (CSP of local.views_csp)
  ordered_cache_behavior {
    path_pattern               = "/v/*"
    target_origin_id           = "mcp"
    viewer_protocol_policy     = "redirect-to-https"
    allowed_methods            = ["GET", "HEAD"]
    cached_methods             = ["GET", "HEAD"]
    compress                   = true
    cache_policy_id            = aws_cloudfront_cache_policy.images.id
    origin_request_policy_id   = data.aws_cloudfront_origin_request_policy.all_viewer_except_host.id
    response_headers_policy_id = aws_cloudfront_response_headers_policy.views.id
    function_association {
      event_type   = "viewer-request"
      function_arn = aws_cloudfront_function.forwarded_host.arn
    }
  }

  restrictions {
    geo_restriction {
      restriction_type = "none"
    }
  }

  viewer_certificate {
    cloudfront_default_certificate = !local.custom_domain
    acm_certificate_arn            = local.acm_certificate_arn
    ssl_support_method             = local.custom_domain ? "sni-only" : null
    minimum_protocol_version       = local.custom_domain ? "TLSv1.2_2021" : null
  }
}

# ─── Sandbox distribution ─────────────────────────────────────────────────────

resource "aws_cloudfront_function" "sandbox_csp" {
  name    = "${var.name}-sandbox-csp"
  runtime = "cloudfront-js-2.0"
  comment = "CSP of the MCP App view sandbox, from the csp query parameter"
  publish = true
  code    = file("${path.module}/../web/sandbox-csp.cjs")
}

resource "aws_cloudfront_distribution" "sandbox" {
  enabled             = true
  comment             = "${var.name} view sandbox"
  default_root_object = "sandbox.html"
  price_class         = var.web_price_class
  http_version        = "http2and3"
  aliases             = local.custom_domain ? [local.sandbox_domain] : []

  origin {
    origin_id                = "web"
    domain_name              = aws_s3_bucket.web.bucket_regional_domain_name
    origin_access_control_id = aws_cloudfront_origin_access_control.web.id
  }

  # sandbox.html: not cached, its CSP depends on the query parameter
  default_cache_behavior {
    target_origin_id       = "web"
    viewer_protocol_policy = "redirect-to-https"
    allowed_methods        = ["GET", "HEAD"]
    cached_methods         = ["GET", "HEAD"]
    compress               = true
    cache_policy_id        = data.aws_cloudfront_cache_policy.disabled.id

    function_association {
      event_type   = "viewer-response"
      function_arn = aws_cloudfront_function.sandbox_csp.arn
    }
  }

  # scripts of sandbox.html
  ordered_cache_behavior {
    path_pattern           = "/assets/*"
    target_origin_id       = "web"
    viewer_protocol_policy = "redirect-to-https"
    allowed_methods        = ["GET", "HEAD"]
    cached_methods         = ["GET", "HEAD"]
    compress               = true
    cache_policy_id        = data.aws_cloudfront_cache_policy.optimized.id
  }

  restrictions {
    geo_restriction {
      restriction_type = "none"
    }
  }

  viewer_certificate {
    cloudfront_default_certificate = !local.custom_domain
    acm_certificate_arn            = local.acm_certificate_arn
    ssl_support_method             = local.custom_domain ? "sni-only" : null
    minimum_protocol_version       = local.custom_domain ? "TLSv1.2_2021" : null
  }
}
