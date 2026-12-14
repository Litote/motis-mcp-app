output "mcp_url" {
  description = "MCP endpoint, to declare as a remote connector (Claude, ChatGPT, VS Code…)."
  value       = "${local.app_origin}/mcp"
}

output "function_url" {
  description = "Lambda function URL, behind the /mcp* behavior of the app distribution."
  value       = aws_lambda_function_url.mcp.function_url
}

output "function_name" {
  value = aws_lambda_function.mcp.function_name
}

output "log_group" {
  value = aws_cloudwatch_log_group.lambda.name
}

output "web_url" {
  description = "Web chat (OpenRouter, bring your own key)."
  value       = "${local.app_origin}/"
}

output "web_bucket" {
  description = "Bucket of the web chat files (make web / CI: aws s3 sync)."
  value       = aws_s3_bucket.web.id
}

output "web_distribution_ids" {
  description = "CloudFront distributions to invalidate after an upload."
  value       = [aws_cloudfront_distribution.app.id, aws_cloudfront_distribution.sandbox.id]
}

output "certificate_validation_records" {
  description = "CNAME records validating the custom domain certificate, to create at the DNS provider (make certificate)."
  value = local.custom_domain ? {
    for option in aws_acm_certificate.web[0].domain_validation_options : option.resource_record_name => option.resource_record_value
  } : {}
}

output "dns_records" {
  description = "CNAME records of the custom domains, to create at the DNS provider."
  value = local.custom_domain ? {
    (var.domain_name)      = aws_cloudfront_distribution.app.domain_name
    (local.sandbox_domain) = aws_cloudfront_distribution.sandbox.domain_name
  } : {}
}

output "kill_switch_function" {
  description = "Lambda setting the reserved concurrency of the MCP function to 0 when the budget is exceeded."
  value       = aws_lambda_function.kill_switch.function_name
}

output "dashboard_url" {
  description = "CloudWatch dashboard of the MCP Lambda (calls, duration, cold starts, errors)."
  value       = "https://${var.aws_region}.console.aws.amazon.com/cloudwatch/home?region=${var.aws_region}#dashboards/dashboard/${aws_cloudwatch_dashboard.lambda.dashboard_name}"
}

output "bot_push_url" {
  description = "Function URL of the Mastodon bots: the endpoint of a bot is <url>bot/push/<id> (docs/MASTODON-BOT.md). Null without bots."
  value       = one(aws_lambda_function_url.bot[*].function_url)
}
