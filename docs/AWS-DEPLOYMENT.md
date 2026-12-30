# AWS deployment

Deployment of the MCP server on AWS Lambda and of the web chat on S3 + CloudFront.
See the [README](../README.md) for an overview and the [MCP server reference](MCP-SERVER.md) for its configuration.

## Deploy on AWS Lambda

`lambda/` packages the server as a GraalVM native executable for the `provided.al2023` runtime, exposed by a public
Lambda function URL (`https://<id>.lambda-url.<region>.on.aws/mcp`). `infra/` holds the Terraform and a Makefile.

Requirements: Docker (the GraalVM build runs in `ghcr.io/graalvm/native-image-community:25`), Terraform,
AWS credentials.

```bash
cd infra
make bootstrap                                 # once per AWS account: state bucket + GitHub Actions deploy and plan roles
cp backend.hcl.sample backend.hcl              # set the state bucket printed by bootstrap
cp terraform.tfvars.sample terraform.tfvars    # set motis_app_contact
make init
make deploy        # make build (native zip: lambda/build/libs/lambda.zip) + terraform apply
make logs
```

`make apply` deploys the zip in `lambda/build/libs/` as it is: it refuses a zip older than the last commit of the server
(`core/`, `lambda/`, `ui/`, Gradle files), which would replace the function deployed by CI with an old one. Run
`make build` first, or `ALLOW_STALE_ZIP=1 make apply` to deploy it anyway.

`bootstrap/` keeps a local state (gitignored): keep `infra/bootstrap/terraform.tfstate`. It reuses the GitHub OIDC
identity provider of the account; on an account without one, run it with `-var create_github_oidc_provider=true`, and
keep that variable on every later apply: without it, Terraform would delete the provider it created (`prevent_destroy`
makes that apply fail instead). To keep it, put `create_github_oidc_provider = true` in `infra/bootstrap/terraform.tfvars`
(gitignored).

A change of `bootstrap/` is applied by hand (`make bootstrap`), **before** the merge of its pull request: the plans of
the pull requests and the deploys check that the configuration applied is the one committed (its fingerprint, kept by
the apply in `bootstrap.sha256` of the state bucket, see `infra/scripts/bootstrap-fingerprint.sh`), and fail until then.
A permission still needed by what runs before the deploy (the deploy role destroying a resource, a role of the code
deployed now) is removed from `bootstrap/` by a later pull request, merged once the deploy is done: an addition and a
removal in the same pull request would leave a time when one of them is missing.
The roles trust the `sub` claim of the GitHub OIDC tokens: `github_sub_prefix` is the immutable prefix of this
repository (`gh api repos/<owner>/<name>/actions/oidc/customization/sub`); for a fork, set your own (or `null` with
legacy claims).

### Architecture

The Lambda runs on **arm64** (Graviton, cheaper than x86_64) by default, Terraform variable `architecture`.
`native-image` compiles for the platform it runs on, so the zip must be built on the same architecture:

- **CI** builds on an arm64 runner (`ubuntu-24.04-arm`), and checks that `bootstrap` is `aarch64`.
- **`make`** builds for the **host** architecture (`LAMBDA_ARCH`, from `uname -m`) and passes the same value to
  Terraform: from an x86_64 host the function runs on x86_64 until the next CI deploy. `LAMBDA_ARCH=arm64` on an
  x86_64 host builds under QEMU emulation, which takes hours.

### Continuous deployment

`.github/workflows/deploy-lambda.yml` (paths `core/`, `lambda/`, `ui/`, `web/`, `infra/`, Gradle files):

| Event            | Jobs                                                                                    |
|------------------|-----------------------------------------------------------------------------------------|
| pull request     | build (tests, native arm64 zip, smoke test in the Lambda runtime emulator), web chat build → `terraform plan` (read-only role) |
| push to `main`   | build → `terraform apply` (deploys the zip) → smoke test of the deployed endpoint → web chat upload |
| manual           | same as a push                                                                          |

The AWS jobs (`terraform plan`, `terraform apply`, web chat upload) are skipped while the `AWS_REGION` variable is not
set: the builds and their smoke tests still run.

A Dependabot pull request cannot read the secrets, so its `terraform plan` is skipped. `terraform-validate.yml` runs
`terraform init` without backend and `terraform validate` in `infra/` and `infra/bootstrap/` on the pull requests that
change them or the workflows, without AWS: a bump of the providers, or of the Terraform version through a bump of
Litote/ci, is checked before its merge.

GitHub configuration:

| Kind                         | Name                                            | Value                                                |
|------------------------------|-------------------------------------------------|------------------------------------------------------|
| secret                       | `AWS_ROLE_ARN`                                  | `deploy_role_arn` output of `make bootstrap`         |
| secret                       | `AWS_PLAN_ROLE_ARN`                             | `plan_role_arn` output of `make bootstrap` (read-only, pull requests) |
| secret (optional)            | `GRADLE_ENCRYPTION_KEY`                         | Gradle configuration cache encryption key            |
| secret (optional)            | `SONAR_TOKEN`                                   | SonarCloud analysis of `ci.yml`                      |
| secret (optional)            | `MOTIS_VECTOR_TILE_URL`                         | vector tiles, e.g. Protomaps hosted API with its key, see [Map tiles](#map-tiles) |
| secret                       | `RELEASE_PLEASE_APP_ID`, `RELEASE_PLEASE_APP_PRIVATE_KEY` | GitHub App of `release-please.yml`      |
| variable                     | `AWS_REGION`                                    | e.g. `eu-west-3`                                     |
| variable                     | `TF_STATE_BUCKET`                               | `state_bucket` output of `make bootstrap`            |
| variable                     | `MOTIS_APP_CONTACT`                             | contact sent in the User-Agent (Transitous policy)   |
| variable (optional)          | `MOTIS_TILE_URL`, `MOTIS_TILE_ATTRIBUTION`      | tile provider                                        |
| variable (optional)          | `MOTIS_VIEW_DOMAINS`                            | dedicated origin of the views per host, JSON: `{"chatgpt":"https://…"}`. Default with `WEB_DOMAIN`: `https://<WEB_DOMAIN>` for ChatGPT, the hash of `https://<WEB_DOMAIN>/mcp/claude` for Claude |
| variable (optional)          | `WEB_DOMAIN`                                    | custom domain of the chat and of the MCP endpoint, see [Custom domain](#custom-domain) |
| variable (optional)          | `MOTIS_APP_TITLE`                               | name of the instance shown by the MCP clients and the web chat, e.g. `Errance` (its website: `https://<WEB_DOMAIN>`) |
| variable (optional)          | `WEB_LEGAL_PAGES`                               | `true`: links of the web chat to `privacy.html`, `chat/privacy.html` and `terms.html`, those of errance.litote.org (to rewrite for another instance, like those of the MCP apps, `apps/privacy.html`, `apps/terms.html`, and of the Mastodon bot, `bot/privacy.html`, `bot/terms.html`) |
| variable (optional)          | `RESERVED_CONCURRENCY`                          | default 30; `-1` while the account concurrency quota is below 40 (new accounts: 10) |
| variable (optional)          | `MONTHLY_BUDGET_USD`                            | monthly budget of the kill switch, default 20, see [Budget and kill switch](#budget-and-kill-switch) |
| variable (optional)          | `BUDGET_ALERT_EMAIL`                            | e-mail address of the budget and abuse alerts        |
| variable (optional)          | `RATE_LIMIT_PER_MINUTE`                         | tool calls a minute of a client, default 100, `0`: no limit, see [Abuse protection](#abuse-protection) |
| variable (optional)          | `WEB_ME_LINKS`                                  | profiles of the instance linked with `rel="me"` from the web chat (verified link of a Mastodon profile), e.g. `https://mastodon.social/@errance` |
| variable (optional)          | `MASTODON_BOTS`                                 | JSON list of the ids of the Mastodon bots expected, e.g. `["errance"]`, default none (no bot function); the next bots need only their SSM parameter, see [MASTODON-BOT.md](MASTODON-BOT.md#adding-a-bot) |
| variable (optional)          | `MASTODON_BOT_REQUESTS_PER_HOUR`                | answers of a Mastodon bot to an account in an hour, default 30, see [MASTODON-BOT.md](MASTODON-BOT.md#asking) |
| variable (optional)          | `MASTODON_BOT_ACCOUNTS`                         | JSON list of the URLs of the profiles of the bots, e.g. `["https://mastodon.social/@errance"]`, shown by the web app, see [MASTODON-BOT.md](MASTODON-BOT.md#adding-a-bot) |
| variable (optional)          | `MASTODON_BOT_REPLIES_KEPT_DAYS`                | days after which the accounts of the bots delete their replies (automated post deletion on Mastodon), told by the web app, default 0: not told |
| variable (optional)          | `MASTODON_BOT_SELF_SERVICE`                     | `true`: anyone installs the bot on their own Mastodon account from `/v/bot-install`, see [MASTODON-BOT.md](MASTODON-BOT.md#installing-on-ones-own-account-self-service); default off. Needs `WEB_DOMAIN` and `make bootstrap` |
| variable (optional)          | `MASTODON_BOT_SELF_SERVICE_MAX`                 | bots installed in self-service at most, default 50 |
| variable (optional)          | `MASTODON_BOT_SELF_SERVICE_REQUESTS_PER_HOUR`   | answers an hour of the bots in self-service together, default 600 |
| variable (optional)          | `MASTODON_BOT_ALERTS`                           | `true`: the alerts of the bots (a train followed, departures every day), see [MASTODON-BOT.md](MASTODON-BOT.md#alerts) |
| environment                  | `production`                                    | deployment branch policy: `main` only                |

The endpoint uses the **stateless** Streamable HTTP mode: successive requests of a client may reach different Lambda
instances, so no session is kept and every request is answered in JSON (no SSE stream, `GET` returns 405). The DNS
rebinding protection is disabled (public endpoint) and CORS is handled by the function URL.

The native image needs reflection/resources metadata, recorded by replaying MCP requests against MOTIS under the
native-image agent: run `make trace` after changing the tools or upgrading the dependencies, and commit
`lambda/src/main/resources/META-INF/native-image`.

The endpoint has no authentication: bound the load on MOTIS and the cost with `reserved_concurrency` and the
[kill switch](#budget-and-kill-switch), and configure a tile provider (`tile_url`) for a public use. The railway overlay
(`rail_overlay`, default `ign`: the railways of Europe below zoom 12 over the vector maps) is described in the
[MCP server reference](MCP-SERVER.md#usage).

### Storage of the function

What outlives a tool call is kept in AWS, the resources created by Terraform (`infra/main.tf`, `infra/feeds.tf`) and given
to the function in its environment. These settings are read by the Lambda only (`lambda/common/…/aws/AwsConfig.kt`): the
[MCP server](MCP-SERVER.md) run as a process (Docker image, from source) keeps everything in memory or in its logs.

| Variable                     | Without it                       |                                              |
|------------------------------|----------------------------------|----------------------------------------------|
| `MOTIS_RESPONSE_CACHE_TABLE` | no shared cache                  | DynamoDB table of the responses of MOTIS shared by the instances, read after a miss of their in-memory cache (partition key `k`, string; TTL attribute `expiresAt`): the geocodings of public places (until the next switch of the server to its newly imported data, see `MOTIS_DATA_UPDATE_TIME`; never one with a number or finding an address, nor one near a position) and the countries of the stations (30 days) |
| `MOTIS_DATA_UPDATE_TIME`     | `05:30 Europe/Berlin` with Transitous, else none | daily time at which the MOTIS server switches to the data it imported, `HH:mm <time zone>`: the geocodings in `MOTIS_RESPONSE_CACHE_TABLE` are kept until the next one (the ids of the stops may change then), 6 hours when none. Transitous: 05:00 Europe/Berlin (`motis_update_time` in its `ansible/hosts`), plus half an hour for the restart |
| `MOTIS_CITY_STATIONS_TABLE`  | in memory                        | DynamoDB table of the stations of the journeys between cities (partition key `pair`, string; TTL attribute `expiresAt`) |
| `MOTIS_SNCF_TRAINS_TABLE`    | feeds downloaded by the tool calls | DynamoDB table of the real time of the SNCF train by train, refreshed out of the tool calls (see [SNCF real-time feeds](#sncf-real-time-feeds)): a tool call reads its trains only; a feed not refreshed for 3, 10 and 30 minutes gives no real time |
| `MOTIS_REPORTS_BUCKET`       | in the logs                      | S3 bucket of the problems reported from the views and the web chat, `reports/yyyy/MM/dd/<id>.json` (a year), its image next to it as `<id>.jpg`, and of the unexpected errors, `errors/yyyy/MM/dd/<id>.json` (14 days; source `<view>-error`, `web-error`, `viewer-error`, `server-error`, `bot-error`, `feeds-error`: once an hour each, 20 an hour at most per instance) (see the [MCP server reference](MCP-SERVER.md#usage)) |
| `AWS_REGION`                 | —                                | region of the tables and buckets (or `AWS_DEFAULT_REGION`), required with any of them; set by the Lambda runtime |
| `AWS_ENDPOINT_URL_DYNAMODB`, `AWS_ENDPOINT_URL_S3` | the endpoints of the region | other endpoints, e.g. DynamoDB Local or a mock of S3 (path style) for the tests |

They are accessed with the credentials of the role of the function.

### Map tiles

Without configuration, the maps use the OpenStreetMap raster tiles, whose usage policy forbids an intensive use. The
vector tiles of the [Protomaps hosted API](https://protomaps.com/api) are free for non-commercial use:

1. Create an API key on protomaps.com, and allow the origins of the views (CORS), on which the tiles are requested:
   - the web chat: its **sandbox** origin, `https://sandbox.<domain_name>` (the views run there, not on the origin of
     the chat);
   - Claude, on `/mcp/claude`: `https://<hash>.claudemcpcontent.com`, the first 32 hexadecimal characters of the
     SHA-256 of `https://<domain_name>/mcp/claude` (see [MCP server reference](MCP-SERVER.md#usage));
   - ChatGPT, on `/mcp/chatgpt`: the origin dedicated to the app (default `https://<domain_name>`), as served by
     ChatGPT under `web-sandbox.oaiusercontent.com`.
2. Store the URL with its key as the secret `MOTIS_VECTOR_TILE_URL` (sensitive Terraform variable `vector_tile_url`):
   `https://api.protomaps.com/tiles/v4/{z}/{x}/{y}.mvt?key=<key>`.

The key is visible in the views (it is in their HTML): the allowed origins limit its use. The hosted API has a soft
limit of 1,000,000 tiles a month: its usage is on the account page of protomaps.com.

## Web chat

Deployment (`infra/web.tf`): an S3 bucket and two CloudFront distributions (chat, sandbox); `config.json` (MCP
endpoint, sandbox URL, allowed origins) is written by Terraform. `make web` (part of `make deploy`) builds and uploads the
files; CI does the same after `terraform apply`. Terraform output `web_url`.

The chat distribution also serves the MCP endpoint: `/mcp*` is proxied to the Lambda function URL, so the chat and its
MCP server share one origin, and the `mcp_url` output is `https://<chat domain>/mcp`. The function URL (output
`function_url`) rejects the requests that do not come through CloudFront: see [Abuse protection](#abuse-protection).

## Custom domain

`domain_name` (GitHub variable `WEB_DOMAIN`) serves the chat on `https://<domain>/` and the MCP endpoint on
`https://<domain>/mcp`; the view sandbox needs another origin: `sandbox_domain_name`, by default `sandbox.<domain>`.
The certificate (ACM, us-east-1 as required by CloudFront) covers both. With a DNS provider outside AWS:

1. Set `domain_name` in `terraform.tfvars`, and run `make certificate`: it requests the certificate and prints its
   validation records (output `certificate_validation_records`).
2. Create these CNAME records at the DNS provider, and the CNAME records of the domains to the distributions: output
   `dns_records` (`terraform output dns_records`), e.g. `motis.example.org. CNAME d111111abcdef8.cloudfront.net.`
3. Set the GitHub variable `WEB_DOMAIN` to the same domain (otherwise the next CI deploy removes it), and run
   `make apply` (or push): it waits until the certificate is issued (15 min at most), then adds the domains to the
   distributions.

The records must stay: ACM renews the certificate with the validation records. The deploy role needs the ACM
permissions of `bootstrap/` (`make bootstrap` again on an account bootstrapped before).

The stations of the journeys between cities are kept in the DynamoDB table `<name>-city-stations` (on demand, TTL of
30 days, read and written by the Lambda): the deploy and plan roles need its permissions in `bootstrap/` (`make bootstrap`
again on an account bootstrapped before).

The responses of MOTIS that do not depend on real time (geocodings of public places, countries of the stations) are
shared by the instances in the DynamoDB table `<name>-response-cache` (on demand, TTL attribute `expiresAt`), read after
a miss of their in-memory cache, within 150 ms: a cold instance gets what another one loaded. The lookups are in the
`timing` lines (`geocode-shared`, `country-shared`). Same permissions: run `make bootstrap` before the next deploy on an
account bootstrapped before, the deploy fails with `AccessDenied` until then.

The problems reported from the views and the web chat are written by the Lambda to the bucket
`<name>-reports-<account id>` (`infra/reports.tf`, `reports/yyyy/MM/dd/<id>.json` and its image `<id>.jpg` if any,
deleted after a year), and the alarm
`<name>-problem-report` sends an e-mail when one arrives. They are personal data (what the users write, their e-mail address
if they give one): the deploy and plan roles manage the bucket but cannot read its objects, read them with your own
credentials (`aws s3 cp s3://<bucket>/reports/ . --recursive`), and delete them on request. The Lambda role needs its
permission in `bootstrap/` (`make bootstrap` again on an account bootstrapped before).

The Lambda role has a permissions boundary, `<name>-lambda-boundary`, created by `bootstrap/`: it is the most this role can
do, whatever the deploy role attaches to it. A Lambda that uses a new AWS service needs that service in this boundary. The
plans of the pull requests and of the deploys check that the inline policies of the roles are allowed by their
boundaries as applied in AWS (`tools/boundaries/`): a permission missing from `bootstrap/`, or added there
without `make bootstrap`, fails the plan rather than being denied at run time. On an
account bootstrapped before, run `make bootstrap` before the next deploy: the deploy fails with `AccessDenied` until then.

## SNCF real-time feeds

The real-time feeds of the SNCF are refreshed out of the tool calls (`infra/feeds.tf`): EventBridge Scheduler runs the
function `<name>-feeds` (the same zip, handler `refresh`, 1024 MB) every minute for the trip updates, every 3 minutes for
the tracks (SIRI Lite, kept as a compact index: 14 MB of XML, about 430 kB) and every 3 minutes for the alerts, one minute after the tracks (never two of them with the trip updates), in the
time zone of Paris, not between 1:00 and 4:00. It writes the trains that changed to the table `<name>-sncf-trains`
(provisioned at 25 WCU and 25 RCU, the free tier), one item per train number, at most 400 units a refresh whatever the
feed (11 units a second over its 35 s: two refreshes at once within the capacity of the table), and keeps what it wrote
of each feed in the same table (item `state#<attribute>`, deflated, without expiry: 18 to 31 units a write, 5 to 8 % of
the capacity of a refresh, read strongly consistent at the start of the next one): a tool call of the MCP function (`MOTIS_SNCF_TRAINS_TABLE`) reads the trains of its
result in a single `BatchGetItem`, instead of downloading and parsing the feeds (3.4 s on average for the SIRI one, 16 %
of timeouts). A feed not refreshed for 3, 10 and 30 minutes gives no real time: the MCP function no longer downloads
the feeds. A feed answered with an error of the server (5xx, a 503 now and then), or whose download failed (network error, timeout, body cut), is downloaded once again 3 seconds later, when the failure came early enough: all the downloads of a refresh end within 25 s of its start, leaving 10 s to the writes of the trains. The server of a feed may be silent for 6 s: the SIRI Lite feed stalls in the middle of its body now and then, without resuming, and is then downloaded again too. Each failed download is logged (level `warn`) with its progress: when the response came, the bytes of the body read, and how long ago the last ones were. The alarm `<name>-feeds-errors` goes off when the refreshes fail 3
times in a period of 15 minutes (all feeds together), `<name>-sncf-trains-not-published` when the trains are not written
to the table, `<name>-sncf-trains-write-throttles` when their writes are throttled, and
`<name>-sncf-trains-write-capacity` and `<name>-sncf-trains-read-capacity` when the table uses more than 60 % of its
capacity on average for an hour, before any throttling. The dashboard shows the units of the table against its capacity
and, by feed, the units of a refresh against its budget (from the lines of the logger `org.litote.motis.mcp.sncf.trains`,
always logged by the refresh function). About 80 000 invocations a month, with the always-free tier of Lambda, and
the writes of the state within the provisioned capacity of the table (no S3 request any more). A table emptied or replaced loses the state with the trains: the next refresh of each feed writes
them all again, within 400 units a refresh: about 15 minutes for the trip updates, up to about an hour for the tracks and
the alerts (every 3 minutes), each feed giving no real time until all its trains are written. The kill switch also stops it. Its roles, `<name>-feeds` and `<name>-feeds-scheduler`, have the boundaries
`<name>-feeds-boundary` and `<name>-feeds-scheduler-boundary` of `bootstrap/`: on an account bootstrapped before, run
`make bootstrap` before the next deploy.

## Log level

In normal operation, the Lambda logs the technical errors only (level `warn`): the tool calls are not logged (privacy
policy). To investigate a problem, the workflow **Lambda log level** (Actions → Lambda log level → Run workflow) sets
the level of the logs, without deploy: `info` logs one line per tool call, `warn` stops it. It sets the variable
`MOTIS_APP_LOG_LEVEL` of the function (`trace`, `debug`, `info`, `warn`, `error`, `off`; `warn` when not set), kept by the deploys (`ignore_changes` in `infra/main.tf`). The new level applies within seconds:
the update of the configuration starts new execution environments.

Whatever this level, the logger `org.litote.motis.mcp.timing` logs one line per tool call without its arguments nor its
result: its duration, the calls to the data sources by endpoint (until their response headers; the real-time feeds also
with their whole load, `<feed>-load`) and the hits of the caches, e.g.

```
INFO org.litote.motis.mcp.timing - departures ok in 1370 ms upstream=12 [stoptimes 7×77ms max 112ms, geocode 460ms, …] cache [geocode 0/1, stationLines 0/1, …]
```

The function `<name>-feeds` logs one line per refresh (level `info`, set by hand on this function), e.g.
`SNCF tracks refreshed: 1776 journeys, 426953 bytes, downloaded in 2.1s, written in 40ms`, and its errors.

The logger `org.litote.motis.mcp.upstream` also logs, whatever this level, one line per data source endpoint called by a
tool call: its number of calls, their total and longest duration, e.g.

```
INFO org.litote.motis.mcp.upstream - stoptimes for departures: 7 calls 539 ms max 112 ms
```

The logger `org.litote.motis.mcp.requests` logs, whatever this level, one line per request, without its arguments: its
HTTP method, path, JSON-RPC method(s), status and duration, and the name of the client software (`clientInfo.name`)
and its protocol version for an `initialize` and for the requests of the stateless protocol (2026-07-28), e.g.

```
INFO org.litote.motis.mcp.requests - POST /mcp/claude initialize 200 in 12 ms client=claude-ai protocol=2025-11-25
```

The dashboard shows the duration of the tool calls (metric `ToolDuration`, all tools together), and four tables of Logs
Insights queries on these lines: the calls and duration (average, p50, p95, max) by tool, the calls and duration
(average, max, total) by data source endpoint (MOTIS/Transitous, real-time feeds), the requests by MCP method (all the
invocations: `initialize`, `tools/list`, `resources/read`…, not only the tool calls) and the requests by client
software (those giving it: `initialize`, and all those of the stateless protocol). These queries are billed per GB
scanned, at each display of the dashboard (the log group over its time range). The same queries can be run in Logs
Insights, e.g. by tool and outcome:

```
filter @message like /org.litote.motis.mcp.timing/
| parse @message "timing - * * in * ms *" as tool, outcome, ms, detail
| stats count(*) as calls, pct(ms, 50) as p50, pct(ms, 95) as p95, max(ms) as max by tool, outcome
```

## Budget and kill switch

`infra/budget.tf` creates a monthly cost budget of the account (`monthly_budget_usd`, GitHub variable
`MONTHLY_BUDGET_USD`, default 20 USD). With `budget_alert_email` (GitHub variable `BUDGET_ALERT_EMAIL`), it sends an
e-mail at 50 % and 80 % of the actual cost and at 100 % of the forecast. At 100 % of the actual cost, it notifies the SNS
topic `<name>-budget`, whose Lambda `<name>-kill-switch` sets the reserved concurrency of the MCP function to 0: every
request then gets HTTP 429.

A budget action applying an SCP would not stop the cost: the function URL is invoked by anonymous callers, outside the
reach of the SCPs. Budgets refreshes the cost a few times a day, so the cost can go over the budget by a few hours of
traffic.

The next deploy (`terraform apply`, so any push to `main`) restores the concurrency: check the cost, or raise the budget,
before. To restore it without a deploy: `aws lambda put-function-concurrency --function-name <name>
--reserved-concurrent-executions 30` (or `delete-function-concurrency` with `RESERVED_CONCURRENCY=-1`), and for the
refresh of the feeds, also stopped: `aws lambda delete-function-concurrency --function-name <name>-feeds`.

The role of the kill switch has its own permissions boundary, `<name>-kill-switch-boundary`, created by `bootstrap/`
with the SNS and Budgets permissions of the deploy and plan roles: on an account bootstrapped before, run
`make bootstrap` before the next deploy.

## Abuse protection

The MCP endpoint is public and anonymous, like a remote connector without OAuth. Besides the reserved concurrency and
the [kill switch](#budget-and-kill-switch), the Lambda checks each request before any work (`RequestGuard.kt`):

- **Origin header**: CloudFront sends a secret header to the function URL (`x-origin-verify`, generated by Terraform,
  `random_password.origin_secret`), so the function URL called directly gets HTTP 403. An origin access control (OAC)
  would sign the requests instead, but Lambda then needs the SHA-256 of the body of every POST in a header sent by the
  client, which the MCP clients (Claude, ChatGPT…) do not send. To change the secret:
  `terraform apply -replace=random_password.origin_secret` (the requests fail until the distribution is deployed, a
  few minutes).
- **Rate limit**: the tool calls (`tools/call`) of a client above `rate_limit_per_minute` a minute (GitHub variable
  `RATE_LIMIT_PER_MINUTE`, default 100, `0`: no limit) get a tool error asking to retry, before any MOTIS call. The
  client is the address of `CloudFront-Viewer-Address` (forwarded by the origin request policy), its /64 network for
  IPv6. The counters are in memory, per Lambda instance: the requests of a client are spread over the instances, so
  the effective limit is up to the reserved concurrency times higher, and a cold start resets them. The connectors of
  Claude.ai and ChatGPT call from their servers: their users share a few addresses, keep the limit wide. The load
  sent to MOTIS does not depend on it: a Lambda instance runs one tool call at a time, so at most the reserved
  concurrency of tool calls call MOTIS at once, whatever the number of clients.
- **MOTIS (Transitous)**: when MOTIS asks to slow down, its calls are paused for its `Retry-After` (10 min at most), per
  instance: by a 429 (rate limit), the requests to the same endpoint only (`plan`, not `stoptimes`), 10 s without
  `Retry-After` (Transitous sends none); by a 503 with a `Retry-After` (overloaded), all of them (30 s with 0). The tool
  calls fail at once with an error asking to retry, without a request to MOTIS (`UpstreamGuard.kt`); the pages `/v` say
  the servers are overloaded in their language and call again by themselves. The journeys of a minute are kept by
  instance (the image of a journey, its text alternative and its page ask the same), and the routing requests (`plan`,
  `one-to-all`) are sent 2 at once by an instance: Transitous accepts 3 connections at once to them by address and
  User-Agent, 20 requests a minute by address, 300 by User-Agent (all the instances), its other endpoints far more
  (`stoptimes`, `geocode`: 1000 a minute), see its
  [nginx configuration](https://github.com/public-transport/transitous/blob/main/ansible/roles/nginx/templates/transitous.conf.j2). The requests of a process to MOTIS are also bounded to 16 at
  once (`MAX_REQUESTS_PER_HOST`). A 503 without `Retry-After` is a failure of a moment, like a 502: the calls go on, an
  optional request failed (e.g. a reverse geocoding) does not fail the next tool calls.

Each rejection is logged with a marker (`ORIGIN_REJECTED` once a minute per instance, `RATE_LIMITED` once per client and
per minute, with a pseudonym of the client: no IP address), counted by a metric filter (`infra/alerts.tf`). A single alarm,
`<name>-abuse`, counts them with the pauses of MOTIS (MOTIS asked to slow down, `UPSTREAM_PAUSED` once per pause and per
instance): it goes off at the first one in 5 minutes and notifies the SNS topic `<name>-alerts`, its e-mail not telling
which marker (see the logs). Like the other alarms of MOTIS: `<name>-upstream-error` (5 requests to MOTIS failed in 5 minutes: 429, 502, 503, 504 or no response,
`UPSTREAM_ERROR`) and `<name>-upstream-requests` (more than `upstream_requests_alarm_per_minute` requests a minute to
MOTIS on average over 5 minutes, default 300, metric `UpstreamRequests`: the endpoints of MOTIS in the lines of the
logger `org.litote.motis.mcp.upstream`), with an e-mail to `budget_alert_email` (to confirm from the e-mail sent by AWS after the first deploy).
A notification is sent when an alarm goes off, not again until it is back to OK.

The dashboard `<name>` (`infra/dashboard.tf`, URL in the output `dashboard_url`) shows the calls, the duration
(min/average/max), the duration of the tool calls (p50/p95/max, metric `ToolDuration`, see [Log level](#log-level)), the calls and duration by tool and by data source, the requests by MCP method and the connections by client software (Logs Insights tables), the cold starts (count and init duration: a metric filter on the `Init Duration` of the `REPORT` lines of the
logs, the metric `InitDuration`), the errors (handler errors, 5xx of the function URL, throttles) and the requests to
MOTIS (sent, failed, pauses). The free tier of CloudWatch has 3 dashboards, 10 custom metrics and 10 alarms a month:
9 metrics and 10 alarms here (with the Mastodon bot), the markers of an abuse sharing one alarm to stay within it.

The metric filters, the alarms, their topic and the dashboard need permissions of the deploy and plan roles created by `bootstrap/`: on
an account bootstrapped before, run `make bootstrap` before the next deploy.
