variable "aws_region" {
  description = "AWS region of the Lambda."
  type        = string
  default     = "eu-west-3"
}

variable "name" {
  description = "Name of the Lambda function and prefix of the related resources."
  type        = string
  default     = "motis-mcp-app"
}

variable "lambda_zip" {
  description = "Lambda package built by `make build` (native executable `bootstrap`)."
  type        = string
  default     = "../lambda/build/libs/lambda.zip"
}

variable "motis_app_contact" {
  description = "E-mail address or website URL sent in the User-Agent: required by the Transitous usage policy."
  type        = string

  validation {
    condition     = length(trimspace(var.motis_app_contact)) > 0
    error_message = "motis_app_contact is required (Transitous usage policy)."
  }
}

variable "commit_sha" {
  description = "Commit deployed, in the version announced by the functions after the release (e.g. 0.1.0+8ef551b). Empty: the release only."
  type        = string
  default     = ""
}

variable "motis_base_url" {
  description = "MOTIS 2 API."
  type        = string
  default     = "https://api.transitous.org/"
}

variable "motis_log_level" {
  description = "Ktor client log level: NONE, INFO, HEADERS, BODY, ALL."
  type        = string
  default     = "NONE"
}

variable "tile_url" {
  description = "Raster tiles of the maps (Leaflet URL template). Empty: OpenStreetMap, whose tile usage policy forbids an intensive use."
  type        = string
  default     = ""
}

variable "tile_attribution" {
  description = "Attribution of the tiles (HTML). Empty: OpenStreetMap contributors."
  type        = string
  default     = ""
}

variable "vector_tile_url" {
  description = "Vector tiles of the Protomaps basemap (MOTIS_VECTOR_TILE_URL), replacing the raster tiles, e.g. https://api.protomaps.com/tiles/v4/{z}/{x}/{y}.mvt?key=<key>. Empty: the raster tiles."
  type        = string
  default     = ""
  # the URL of the hosted API contains its key
  sensitive = true
}

variable "rail_overlay" {
  description = "Railways drawn over the maps (MOTIS_RAIL_OVERLAY), comma-separated: ign (France), openrailwaymap (the world, elsewhere than France with ign). Over the vector maps, only ign, below zoom 12. Empty: none."
  type        = string
  default     = "ign"
}

variable "view_domains" {
  description = "Dedicated origin of the views (_meta.ui.domain, format defined by each host) on the endpoint /mcp/<host> of a host: chatgpt, claude. Default with domain_name: https://<domain_name> for chatgpt, the hash of https://<domain_name>/mcp/claude for claude. E.g. to allowlist it at the tile provider."
  type        = map(string)
  default     = {}

  validation {
    condition     = alltrue([for host in keys(var.view_domains) : contains(["chatgpt", "claude"], host)])
    error_message = "view_domains keys must be chatgpt or claude."
  }
}

variable "architecture" {
  description = "Lambda architecture, matching the native executable: arm64 (CI build on an arm64 runner) or x86_64. `make` passes the host's."
  type        = string
  default     = "arm64"

  validation {
    condition     = contains(["arm64", "x86_64"], var.architecture)
    error_message = "architecture must be arm64 or x86_64."
  }
}

variable "memory_mb" {
  description = "Memory of the Lambda (the CPU is proportional): the heap of the native image takes up to 60% of it (lambda/build.gradle.kts). 512 MB froze an instance after a few long-distance journeys (their shapes). 1769 MB is one whole vCPU: more memory only adds a second one."
  type        = number
  default     = 1769
}

variable "timeout_seconds" {
  description = "Timeout of an invocation: the tools wait for MOTIS (journey planning, isochrones)."
  type        = number
  default     = 60
}

variable "reserved_concurrency" {
  description = "Max concurrent executions, bounding the load on MOTIS and the cost. -1: no reservation (account limit). A page opening several views at once on cold instances (a cold start each, ~600 ms) reached 10: a request beyond is throttled (429)."
  type        = number
  default     = 30
}

variable "rate_limit_per_minute" {
  description = "Tool calls a minute of a client (IPv4 address, IPv6 /64) on one Lambda instance, in memory: the effective limit is up to reserved_concurrency times higher. The connectors of Claude.ai and ChatGPT call from their servers: their users share a few addresses. 0: no limit."
  type        = number
  default     = 100

  validation {
    condition     = var.rate_limit_per_minute >= 0 && floor(var.rate_limit_per_minute) == var.rate_limit_per_minute
    error_message = "rate_limit_per_minute must be a positive integer or 0."
  }
}

variable "upstream_requests_alarm_per_minute" {
  description = "Requests a minute to MOTIS (on average over 5 minutes) above which an alarm is sent (alerts.tf)."
  type        = number
  default     = 300

  validation {
    condition     = var.upstream_requests_alarm_per_minute > 0
    error_message = "upstream_requests_alarm_per_minute must be positive."
  }
}

variable "cors_allow_origins" {
  description = "Origins allowed by CORS (browser-based MCP clients and inspectors)."
  type        = list(string)
  default     = ["*"]
}

variable "log_retention_days" {
  description = "Retention of the CloudWatch logs."
  type        = number
  default     = 14
}

variable "web_price_class" {
  description = "CloudFront price class of the web chat distributions (PriceClass_100: North America and Europe)."
  type        = string
  default     = "PriceClass_100"
}

variable "domain_name" {
  description = "Custom domain of the web chat and of the MCP endpoint (https://<domain>/mcp), e.g. motis.example.org. Empty: the CloudFront domains. DNS managed outside AWS: see docs/AWS-DEPLOYMENT.md."
  type        = string
  default     = ""

  validation {
    condition     = var.domain_name == "" || can(regex("^([a-z0-9-]+\\.)+[a-z]{2,}$", var.domain_name))
    error_message = "domain_name must be a lowercase domain name, without scheme nor path."
  }
}

variable "sandbox_domain_name" {
  description = "Domain of the view sandbox, another origin than domain_name. Empty: sandbox.<domain_name>."
  type        = string
  default     = ""
}

variable "monthly_budget_usd" {
  description = "Monthly budget of the account (USD): when the actual cost reaches it, the kill switch sets the reserved concurrency of the MCP function to 0 (budget.tf)."
  type        = number
  default     = 20

  validation {
    condition     = var.monthly_budget_usd > 0
    error_message = "monthly_budget_usd must be positive."
  }
}

variable "budget_alert_email" {
  description = "E-mail address of the budget alerts (50 % and 80 % of the actual cost, 100 % of the forecast, kill switch) and of the abuse alarms (alerts.tf). Empty: no e-mail, the kill switch only."
  type        = string
  default     = ""
}

variable "app_title" {
  description = "Title of the instance shown by the MCP clients (MOTIS_APP_TITLE) and by the web chat, e.g. Errance. Empty: the title of the project."
  type        = string
  default     = ""
}

variable "legal_pages" {
  description = "Links of the web chat to its privacy policy and terms of use (web/public/privacy.html, terms.html): those of errance.litote.org, to rewrite for another instance."
  type        = bool
  default     = false
}

variable "mastodon_bots" {
  description = "Ids of the Mastodon bots expected (bot.tf, docs/MASTODON-BOT.md), each configured by the SSM SecureString parameter /<name>/bot/<id> written after its enrolment: one without parameter is reported. Any other parameter /<name>/bot/<id> is a bot too, without a deploy. Empty: no bot function."
  type        = set(string)
  default     = []

  validation {
    condition     = alltrue([for id in var.mastodon_bots : can(regex("^[a-z0-9-]{1,32}$", id))])
    error_message = "The id of a bot is made of lowercase letters, digits and - (at most 32)."
  }
}

variable "mastodon_bot_requests_per_hour" {
  description = "Answers of a Mastodon bot to an account in an hour: beyond, a notice once, then nothing until the next hour (bot.tf)."
  type        = number
  default     = 30
}

variable "mastodon_bot_accounts" {
  description = "URLs of the Mastodon profiles of the bots (https://mastodon.social/@errance), shown by the web app on the page telling how to ask them (/v/bot) and on its home page. Empty: no bot shown."
  type        = list(string)
  default     = []

  validation {
    condition     = alltrue([for url in var.mastodon_bot_accounts : can(regex("^https://[^/\\s]+/@[\\w.-]+/?$", url))])
    error_message = "A bot account is the URL of its Mastodon profile, e.g. https://mastodon.social/@errance."
  }
}

variable "mastodon_bot_replies_kept_days" {
  description = "Days after which the Mastodon accounts of the bots delete their replies (automated post deletion, set in their profile on Mastodon), told by the web app. 0: not told."
  type        = number
  default     = 0
}

variable "mastodon_bot_self_service" {
  description = "Installation of the bot on their own Mastodon account by anyone, from the page /v/bot-install of the web app, without the operator (bot.tf, docs/MASTODON-BOT.md): needs a bot function (mastodon_bots) and the custom domain (domain_name). Off by default."
  type        = bool
  default     = false

  validation {
    condition     = !var.mastodon_bot_self_service || (length(var.mastodon_bots) > 0 && var.domain_name != "")
    error_message = "The installation of bots in self-service needs a bot function (mastodon_bots, at least one bot of the operator) and the custom domain (domain_name): the redirect URI of the OAuth applications."
  }
}

variable "mastodon_bot_self_service_max" {
  description = "Bots installed in self-service at most (mastodon_bot_self_service): beyond, the installation is refused. Each one is swept every 15 minutes."
  type        = number
  default     = 50

  validation {
    condition     = var.mastodon_bot_self_service_max >= 1 && floor(var.mastodon_bot_self_service_max) == var.mastodon_bot_self_service_max
    error_message = "A whole number of bots in self-service, at least one."
  }
}

variable "mastodon_bot_self_service_requests_per_hour" {
  description = "Answers in an hour of all the bots installed in self-service together (mastodon_bot_self_service), the MOTIS server being a shared service: beyond, their mentions are ignored until the next hour. The bots of the operator are not counted."
  type        = number
  default     = 600

  validation {
    condition     = var.mastodon_bot_self_service_requests_per_hour >= 1 && floor(var.mastodon_bot_self_service_requests_per_hour) == var.mastodon_bot_self_service_requests_per_hour
    error_message = "A whole number of answers an hour, at least one."
  }
}

variable "mastodon_bot_alerts" {
  description = "Alerts asked to the Mastodon bots of the operator (bot.tf, docs/MASTODON-BOT.md): a train followed until a station, departures or a journey sent every day at an hour. They call the MOTIS server without anyone asking at that moment: tell its operator before (Transitous asks it). Needs a bot function (mastodon_bots). Off by default."
  type        = bool
  default     = false

  validation {
    condition     = !var.mastodon_bot_alerts || length(var.mastodon_bots) > 0
    error_message = "The alerts need a bot function (mastodon_bots, at least one bot of the operator)."
  }
}

variable "mastodon_bot_images_per_30_minutes" {
  description = "Images posted by a Mastodon bot in 30 minutes, all its replies together, beyond which it replies with text: under the limit of media uploads of its server (30 in 30 minutes by default on Mastodon)."
  type        = number
  default     = 25
}
