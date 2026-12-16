# Contributing

## Introduction

The MCP server is written in Kotlin with the [MCP Kotlin SDK](https://github.com/modelcontextprotocol/kotlin-sdk) and
calls MOTIS with [motis-ktor-client](https://github.com/Litote/motis-ktor-client). Its tools return a text summary for
the model and structured data rendered by interactive views (maps, departure boards) in hosts supporting MCP Apps. Hosts without MCP Apps support still get the text.

## Prerequisites

- JDK 25 (Gradle toolchain, provisioned automatically)
- Gradle 9+ (use the wrapper: `./gradlew`)
- Node.js 26+ (npm on the `PATH`, or `-Pnpm=/path/to/npm`): the views (`ui/`) are bundled by the Gradle build
- For the Lambda: Docker and Terraform (see [Deploy on AWS Lambda](docs/AWS-DEPLOYMENT.md#deploy-on-aws-lambda))

## Structure

```
core/     Kotlin MCP server, shared by the two deliverables: no AWS, no HTTP engine
  MotisGateway        MOTIS clients, place resolution, error mapping
  ServerStores        what outlives a tool call (caches, stores, reports), given by the deliverable
  tools/              tool definitions (schemas, summaries)
  dto/                compact structured content for the views, polyline clipping
  apps/AppResources   ui:// resources (text/html;profile=mcp-app), CSP, tool _meta.ui
docker/   the server as a process (stdio, Streamable HTTP on Ktor CIO): the Docker image (Dockerfile), installDist
ui/       views (TypeScript, Vite, Leaflet), bundled in a single HTML file for all the tools
lambda/   AWS Lambda executable (GraalVM native): its handler chooses the function (Main.kt), native-image metadata
  smoke-test/         smoke test of the native executable (`:lambda:smokeTest`, MOTIS mocked by MockMotisServer.kt)
  common/             what the functions share (`:lambda:common`): the loop of the runtime, the function URL events,
                      the stores in DynamoDB and S3 configured from the environment (aws/AwsConfig)
  mcp/                the MCP function (`:lambda:mcp`): function URL events run through a Ktor engine without socket, RequestGuard
  feeds/              the refresh of the SNCF feeds (`:lambda:feeds`, infra/feeds.tf)
  bot/                the function of the Mastodon bots (`:lambda:bot`, infra/bot.tf): their pushes, the sweep of their mentions
mastodon-bot/  the Mastodon bot without AWS: grammar of the requests, replies, Web Push, enrolment (docs/MASTODON-BOT.md)
infra/    Terraform (Lambda, function URL, web chat on S3 + CloudFront) and Makefile (native build in Docker, deploy)
web/      web chat (OpenRouter, assistant-ui): agent loop in the browser, views in a sandbox
  nginx/              Docker image of the web chat (nginx + njs), smoke test
compose.yaml          MCP server and web chat on localhost
```

## Coding conventions

Follow the [official Kotlin conventions](https://kotlinlang.org/docs/coding-conventions.html).

Every property (top-level, of a class or of an object) is declared with its type, e.g.
`private val results: Map<Int, TtlCache<String, CallToolResult>> = …`, the initializer then without the type arguments
it would repeat (`TtlCache(…)`, `mutableListOf()`). Local variables keep the inferred type. The only exception is an
anonymous object (`object : Clock { var now … }`) whose own members are used: it has no type to declare.

## Translations

The texts of the views and of the web chat are in `ui/src/shared/locales/` and `web/src/locales/`: one flat JSON
file per language, named by its BCP 47 tag (`de.json`, `pt.json`, `zh-Hans.json`…), English being the reference and the
fallback. Adding a language is adding its two files, picked up by the build.

- Placeholders are written `{name}`, and must be those of the English text.
- A text that depends on a number has one key per plural form of the language (`transfers_one`, `transfers_few`,
  `transfers_other`…, the categories of `Intl.PluralRules`), chosen by its `count` placeholder.

The `i18n` tests of `ui/` and `web/` check each file against English: missing or unknown keys, placeholders, plural
forms, HTML characters (the texts are inserted unescaped). Vitest caches the list of the files: after adding one,
delete `node_modules/.vitest-cache` if the tests do not see it.

## Commit signing

All commits merged into `main` **must be signed**.

See [Signing commits](https://docs.github.com/en/authentication/managing-commit-signature-verification/signing-commits)

## Conventional Commits

All PR titles **must** follow the [Conventional Commits](https://www.conventionalcommits.org/) specification.
This is enforced automatically via `amannn/action-semantic-pull-request` in `ci.yml`.

### Branch naming

PR branches should mirror the PR title using the same Conventional Commits type as prefix:

```
<type>/<short-kebab-description>

# Examples:
feat/rentals-view
fix/departures-time-zone
chore/update-motis-client
```

| Type | Version bump | When to use |
|------|-------------|-------------|
| `feat:` | Minor (`0.3.0` → `0.4.0`) | New user-facing feature (tool, view, web chat feature) |
| `fix:` | Patch (`0.3.0` → `0.3.1`) | Bug fix |
| `perf:` | Patch | Performance improvement |
| `feat!:` / `BREAKING CHANGE:` | Major (`0.3.0` → `1.0.0`) | Breaking change (tool renamed or removed, incompatible parameters) |
| `chore:`, `docs:`, `test:`, `refactor:`, `ci:` | No release | Internal changes |

> **Note:** While the major version is `0`, `feat:` commits bump the minor version (not major). This is controlled by `bump-minor-pre-major: true` in `release-please-config.json`.

## Tests

No test needs network access:

- `core/`, `docker/`, `lambda/`: the MCP tools against a mocked MOTIS API (Ktor `MockEngine`), with answers recorded from Transitous
  (`core/src/test/resources/motis`);
- `ui/` (vitest, jsdom): the views, loaded with a fake MCP Apps host, rendering results of the server
  (`ui/src/test/*.json`);
- `web/` (vitest, jsdom and Testing Library): the agent loop, the OpenRouter and MCP clients, the sandbox and the React
  components.

```bash
./gradlew check jacocoAggregatedReport   # server and lambda tests, coverage
cd ui && npm run coverage                # views tests (npm test: without coverage)
cd web && npm run coverage               # web chat tests
```

The pull requests also build the native Lambda and run it in the Lambda runtime emulator with MOTIS mocked
(`:lambda:smokeTest`, `deploy-lambda.yml`), and build the web chat image and run its smoke test
(`web/nginx/smoke-test.sh`, `ci.yml`).

### Agent evaluation

`web/eval/` checks what models do with the tools: each scenario (a user message, e.g. "Comment aller de Lyon Part-Dieu
à Grenoble demain à 8h ?") is sent to the agent of the web chat, and its tool calls and answer are checked. It needs an
OpenRouter key and a running MCP server, and is not run by CI: see [web/eval/README.md](web/eval/README.md).

## Quality

The CI (`ci.yml`) analyses the project with [SonarCloud](https://sonarcloud.io/summary/new_code?id=Litote_motis-mcp-app)
(`SONAR_TOKEN` secret): the Kotlin modules with their JaCoCo coverage, the views (`ui/`), the web chat (`web/`) and the
Terraform (`infra/`). To run the analysis locally, set `systemProp.sonar.token=<token>` in `~/.gradle/gradle.properties`:

```bash
./gradlew check jacocoAggregatedReport sonar -Dsonar.branch.name=$(git branch --show-current)
```

`sonar` waits for the quality gate and fails if it is not OK.

The GitHub workflows are audited by [zizmor](https://docs.zizmor.sh) (`zizmor.yml`), and the dependencies (Gradle, npm,
GitHub Actions, Terraform providers, Docker base images) are updated by Dependabot.

## Dependency verification

Gradle checks the dependencies against `gradle/verification-metadata.xml`. `dependabot-gradle-verification.yml` updates it on the Dependabot pull requests. After another dependency change:

```bash
./gradlew --write-verification-metadata sha256 --no-configuration-cache resolveAllDependencies :lambda:collectReachabilityMetadata :core:compileTestKotlin :docker:compileTestKotlin :lambda:compileTestKotlin -x :core:npmInstall -x :core:buildUi
```

## Before opening a PR

```bash
(cd ui && npm run coverage) && (cd web && npm run coverage)
./gradlew check jacocoAggregatedReport sonar -Dsonar.branch.name=$(git branch --show-current)
```

`sonar` must pass: it fails if the quality gate is not OK. It requires `systemProp.sonar.token` in
`~/.gradle/gradle.properties`; without a token, let the CI run the analysis.

After a change of the tools or a dependency upgrade, re-record the native-image metadata and commit
`lambda/src/main/resources/META-INF/native-image`:

```bash
cd infra && make trace
```

## Release

Releases are automated by [release-please](https://github.com/googleapis/release-please) (`release-please.yml`), from
the Conventional Commits:

1. each push on `main` updates the release PR (version in `.release-please-manifest.json`, `CHANGELOG.md`);
2. merging the release PR creates the tag and a **draft** GitHub release;
3. the `docker` job builds the image for `linux/amd64` and `linux/arm64`, with its provenance and SBOM, pushes it to
   `ghcr.io/litote/motis-mcp-app` (`docker-publish` action of [Litote/ci](https://github.com/Litote/ci)) and runs a
   smoke test (`tools/list` over stdio);
4. the `docker-web` job does the same for the web chat image `ghcr.io/litote/motis-mcp-app-web`
   (`web/nginx/smoke-test.sh`);
5. the draft release is published once both images are pushed;
6. the `mcp-registry` job publishes the version to the [MCP registry](https://registry.modelcontextprotocol.io), as
   two entries: `org.litote/motis-mcp-app` (`server.json`: the server, its Docker image, any MOTIS server) and
   `org.litote/errance` (`errance.server.json`: Errance, its hosted instance on Transitous, remote endpoint). The
   ownership of `org.litote` is proved by an Ed25519 key (secret `MCP_PRIVATE_KEY`) whose public key is in a TXT record
   of litote.org.

The images are tagged `<version>`, `<major>.<minor>` and `latest`. The version published is the tag version:
`VERSION_NAME` in `gradle.properties` stays `main-SNAPSHOT`.
A failed release can be published again with the `workflow_dispatch` trigger of `release-please.yml` (input: the tag).

```bash
# local images
docker build -t motis-mcp-app .
docker build -t motis-mcp-app-web web
```

## Deployment

Two options available

- **Self-hosting**: the MCP server and the web chat on a local machine or any Docker host, with Docker Compose
  (`docker compose up`) or from the sources: see [Self-hosting](docs/SELF-HOSTING.md).
- **AWS**: the MCP server on AWS Lambda (GraalVM native executable, public function URL), and the web chat on
  S3 + CloudFront, with Terraform and GitHub Actions: see [AWS deployment](docs/AWS-DEPLOYMENT.md).

A merge on `main` deploys the Lambda and the web chat (`deploy-lambda.yml`, `production` environment), independently
of the releases (see [Continuous deployment](docs/AWS-DEPLOYMENT.md#continuous-deployment)). A pull request
runs the native build, its smoke test in the Lambda runtime emulator and a `terraform plan` with a read-only role.
