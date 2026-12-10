ROOT  := $(abspath ..)
ZIP   := $(ROOT)/lambda/build/libs/lambda.zip
TF    := terraform
IMAGE := ghcr.io/graalvm/native-image-community:25
CACHE := motis-gradle-native-cache

# Lambda architecture (Terraform `architecture`). native-image compiles for the platform it runs on, so the default is
# the host's: a cross build runs under QEMU emulation, which takes hours. CI deploys arm64 (arm64 runner); a deploy
# from an x86_64 host runs the function on x86_64 until the next CI deploy.
LAMBDA_ARCH     ?= $(if $(filter arm64 aarch64,$(shell uname -m)),arm64,x86_64)
LAMBDA_PLATFORM := $(if $(filter x86_64,$(LAMBDA_ARCH)),linux/amd64,linux/arm64)
# the commit in the version announced by the functions (infra/main.tf), as in a deploy by the CI
TF_VARS         := -var="lambda_zip=$(ZIP)" -var="architecture=$(LAMBDA_ARCH)" \
                   -var="commit_sha=$(shell git -C $(ROOT) rev-parse HEAD)"

# GraalVM native build in Docker. The views (ui/) are bundled on the host, the image has no Node.js;
# motis-ktor-client snapshots are read from the host ~/.m2.
DOCKER_GRADLE = docker run --rm \
	--platform $(LAMBDA_PLATFORM) \
	$(DOCKER_GRADLE_ARGS) \
	--entrypoint sh \
	--user $(shell id -u):$(shell id -g) \
	-e GRADLE_USER_HOME=/gradle-home \
	-e "GRADLE_OPTS=-Dorg.gradle.native=false" \
	-e MOTIS_APP_CONTACT \
	-v "$(ROOT):/project" \
	-v $(CACHE):/gradle-home \
	-v "$(HOME)/.m2:/m2:ro" \
	-w /project \
	$(IMAGE) \
	-c
GRADLE := ./gradlew --no-daemon --console=plain -Dmaven.repo.local=/m2/repository \
	-Pkotlin.compiler.execution.strategy=in-process -x :core:npmInstall -x :core:buildUi

# ─── Build ────────────────────────────────────────────────────────────────────

.PHONY: build
build: ui resvg gradle-permissions
	$(DOCKER_GRADLE) "$(GRADLE) :lambda:packageNative"
	@echo "✓ Lambda zip ($(LAMBDA_ARCH)): $(ZIP)"

# libresvg.so, the rasterizer of the images, for the Lambda architecture (native/resvg), put in lib/ of the zip
.PHONY: resvg
resvg:
	docker build --platform $(LAMBDA_PLATFORM) --output type=local,dest=$(ROOT)/native/build/$(LAMBDA_ARCH) $(ROOT)/native/resvg

# DynamoDB Local of `make trace`, with the table of the stations of the journeys between cities: the image of the
# workflows, updated by Dependabot (.github/dynamodb-local/Dockerfile)
DYNAMODB_IMAGE := $(shell sed -n 's/^FROM //p' $(ROOT)/.github/dynamodb-local/Dockerfile)
DYNAMODB_PORT  := 18000
DYNAMODB_AWS   := AWS_ACCESS_KEY_ID=local AWS_SECRET_ACCESS_KEY=local AWS_REGION=eu-west-3 aws dynamodb --endpoint-url http://localhost:$(DYNAMODB_PORT) --no-cli-pager

# Re-records the native-image metadata (lambda/src/main/resources/META-INF/native-image) by replaying MCP requests
# against MOTIS and DynamoDB Local under the native-image agent: run it after a change of the tools or of the dependencies.
.PHONY: trace
trace: DOCKER_GRADLE_ARGS = --add-host=host.docker.internal:host-gateway \
	-e AWS_ACCESS_KEY_ID=local -e AWS_SECRET_ACCESS_KEY=local -e AWS_REGION=eu-west-3 \
	-e AWS_ENDPOINT_URL_DYNAMODB=http://host.docker.internal:$(DYNAMODB_PORT) \
	-e MOTIS_CITY_STATIONS_TABLE=city-stations
trace: ui gradle-permissions
	docker run -d --rm --name motis-trace-dynamodb -p $(DYNAMODB_PORT):8000 $(DYNAMODB_IMAGE) > /dev/null
	trap 'docker stop motis-trace-dynamodb > /dev/null' EXIT; \
	until $(DYNAMODB_AWS) list-tables > /dev/null 2>&1; do sleep 1; done; \
	$(DYNAMODB_AWS) create-table --table-name city-stations --billing-mode PAY_PER_REQUEST \
		--attribute-definitions AttributeName=pair,AttributeType=S --key-schema AttributeName=pair,KeyType=HASH > /dev/null; \
	$(DOCKER_GRADLE) "$(GRADLE) :lambda:tracing -Pagent && $(GRADLE) :lambda:metadataCopy"; \
	$(DYNAMODB_AWS) scan --table-name city-stations --query 'Items[].pair.S' --output text

.PHONY: ui
ui:
	cd $(ROOT) && ./gradlew --console=plain :core:buildUi

# The cache volume is created by Docker as root
.PHONY: gradle-permissions
gradle-permissions:
	docker run --rm -v $(CACHE):/gradle-home alpine chown -R $(shell id -u):$(shell id -g) /gradle-home

# ─── Deploy ───────────────────────────────────────────────────────────────────

# Once per AWS account: Terraform state bucket and GitHub Actions OIDC deploy role (local state, see bootstrap/)
.PHONY: bootstrap
bootstrap:
	cd bootstrap && $(TF) init && $(TF) apply
	@echo "⚠️  Put the state bucket shown above into backend.hcl (see backend.hcl.sample)"

.PHONY: init
init:
	$(TF) init -backend-config=backend.hcl

.PHONY: plan
plan:
	$(TF) plan $(TF_VARS)

# Custom domain (domain_name): requests the certificate and prints its validation records, to create at the DNS
# provider before `make apply` (which waits until the certificate is issued)
.PHONY: certificate
certificate:
	$(TF) apply $(TF_VARS) -target=aws_acm_certificate.web
	$(TF) output certificate_validation_records

# Sources of the Lambda zip: a zip older than their last commit would deploy an old function (ALLOW_STALE_ZIP=1 to skip)
ZIP_SOURCES := core lambda lambda-common lambda-feeds lambda-mcp ui gradle build.gradle.kts settings.gradle.kts gradle.properties

.PHONY: check-zip
check-zip:
	@test -f $(ZIP) || (echo "✗ $(ZIP) missing: run make build" && exit 1)
	@if [ -z "$(ALLOW_STALE_ZIP)" ]; then \
		zip_time=$$(date -r $(ZIP) +%s); \
		source_time=$$(cd $(ROOT) && git log -1 --format=%ct -- $(ZIP_SOURCES)); \
		if [ "$$zip_time" -lt "$$source_time" ]; then \
			echo "✗ $(ZIP) ($$(date -r $(ZIP) '+%F %T')) is older than the last commit of the server" \
				"($$(cd $(ROOT) && git log -1 --format='%h %ci' -- $(ZIP_SOURCES))): run make build (or ALLOW_STALE_ZIP=1)"; \
			exit 1; \
		fi; \
	fi

# Deploys the zip built by `make build`
.PHONY: apply
apply: check-zip
	$(TF) apply $(TF_VARS)

.PHONY: deploy
deploy: build apply web

# Web chat (web/): build, upload to the bucket, invalidate the CDN. config.json is written by Terraform (make apply).
.PHONY: web
web:
	cd $(ROOT)/web && npm ci --no-audit --no-fund && npm test && npm run build
	aws s3 sync $(ROOT)/web/dist/assets s3://$$($(TF) output -raw web_bucket)/assets \
		--cache-control "public, max-age=31536000, immutable"
	aws s3 sync $(ROOT)/web/dist s3://$$($(TF) output -raw web_bucket) --delete \
		--exclude "assets/*" --exclude config.json --cache-control "no-cache"
	aws s3 cp $(ROOT)/web/dist/.well-known/openai-apps-challenge \
		s3://$$($(TF) output -raw web_bucket)/.well-known/openai-apps-challenge --content-type text/plain --cache-control "no-cache"
	for id in $$($(TF) output -json web_distribution_ids | jq -r '.[]'); do \
		aws cloudfront create-invalidation --distribution-id $$id --paths "/*" --no-cli-pager > /dev/null; done
	@echo "✓ Web chat: $$($(TF) output -raw web_url)"

.PHONY: logs
logs:
	aws logs tail $$($(TF) output -raw log_group) --follow
