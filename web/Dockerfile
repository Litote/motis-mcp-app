# syntax=docker/dockerfile:1

# Web chat (web/) on nginx: the app and the view sandbox on two ports (two origins), the CSP of the sandbox built by njs
# from web/sandbox-csp.cjs. The files are built once on the build platform: the target images only copy them.

# ─── Build ────────────────────────────────────────────────────────────────────
FROM --platform=$BUILDPLATFORM node:26-bookworm-slim@sha256:91800df00693b328158b9ed5ed77eb28d63afdba500fed37789eed57dc17e214 AS build
WORKDIR /build
COPY package.json package-lock.json ./
# without the CUDA libraries of onnxruntime-node (of Transformers.js), downloaded from NuGet and not used
RUN ONNXRUNTIME_NODE_INSTALL=skip npm ci --no-audit --no-fund
COPY . ./
RUN npm run build \
    # config.json is rendered when the container starts (nginx/templates)
    && rm dist/config.json \
    && cat sandbox-csp.cjs nginx/sandbox-csp.njs.js > sandbox-csp.js

# ─── Runtime ──────────────────────────────────────────────────────────────────
FROM nginx:1.31.11-alpine@sha256:25a0ee122bb000ec1286aa01f6dd34c8e01fb1a2c730e723398c513093cdc2c8
ARG VERSION_NAME=main-SNAPSHOT
LABEL org.opencontainers.image.title="motis-mcp-app-web" \
      org.opencontainers.image.description="Web chat (OpenRouter) of motis-mcp-app, with the MCP App views" \
      org.opencontainers.image.source="https://github.com/Litote/motis-mcp-app" \
      org.opencontainers.image.licenses="AGPL-3.0-or-later" \
      org.opencontainers.image.version="$VERSION_NAME"
# Public URLs, as seen by the browser
ENV MCP_URL=http://localhost:3001/mcp \
    APP_ORIGIN=http://localhost:8080 \
    SANDBOX_ORIGIN=http://localhost:8081 \
    # name of the instance (no double quote), and links to its privacy.html and terms.html (true or false)
    APP_TITLE="MOTIS explorer" \
    LEGAL_PAGES=false \
    # the Mastodon bots of the instance (JSON, null for none): {"accounts": ["https://mastodon.example/@bot"], "requestsPerHour": 30}
    BOT=null \
    # MCP server as seen by this container, for the pages /v and the images /img (no trailing slash)
    MCP_UPSTREAM=http://mcp:3001 \
    # the DNS servers of the container in NGINX_LOCAL_RESOLVERS, for the resolver of the template
    NGINX_ENTRYPOINT_LOCAL_RESOLVERS=1
RUN rm /etc/nginx/conf.d/default.conf /usr/share/nginx/html/*
COPY nginx/nginx.conf /etc/nginx/nginx.conf
COPY nginx/templates /etc/nginx/templates
COPY --from=build /build/sandbox-csp.js /etc/nginx/njs/sandbox-csp.js
COPY --from=build /build/dist /usr/share/nginx/html
EXPOSE 8080 8081
