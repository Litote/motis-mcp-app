# syntax=docker/dockerfile:1

# MCP server (stdio or Streamable HTTP) on a JVM. The views and the jar are built once on the build platform. The Java
# runtime (jlink) and the AOT cache depend on the target platform (linux/amd64, linux/arm64), so they are made on it. The CI
# and the release build each platform on a runner of its own (ci.yml, release-please.yml).

# ─── Views (ui/) ──────────────────────────────────────────────────────────────
FROM --platform=$BUILDPLATFORM node:26-bookworm-slim@sha256:add5c17c14752c54d2f3d519ec46a3815684d41c33f198bcb09fb998f7dcbf68 AS ui
WORKDIR /build/ui
COPY ui/package.json ui/package-lock.json ./
RUN npm ci --no-audit --no-fund
COPY ui/ ./
RUN npm run build

# ─── resvg: the rasterizer of the images (render/Resvg.kt), for the target platform ───────────────────────────────
# The build stage of native/resvg/Dockerfile (the library of the Lambda): keep both in step.
FROM amazonlinux:2023.12.20261127.0@sha256:3d8551cc614021b91b8079a8924cc32b8e95c556da686740db2ac38dec438987 AS resvg
ARG RUSTUP_VERSION=1.29.3
ARG RUST_TOOLCHAIN=1.100.1
ARG RESVG_VERSION=0.51.0
ARG RESVG_SHA256=234bf9455fd378575d82e378cd776d3c08b9e9acf7e21f941c79ad2e069eec49
RUN dnf install -y gcc tar xz && dnf clean all
RUN set -eu; \
    arch="$(uname -m)"; \
    case "$arch" in \
      x86_64) sha=b1c8cb14e30889e7e2999e6b69e62d9e9b9ffc0f4df8180564d306d9680e6c55 ;; \
      aarch64) sha=9f608c142e0e38a78957d0661ba1dfaf0b6fb37184cfaa4b9a0aa57af6184282 ;; \
      *) echo "unsupported architecture $arch" >&2; exit 1 ;; \
    esac; \
    curl -fsSL -o /tmp/rustup-init "https://static.rust-lang.org/rustup/archive/${RUSTUP_VERSION}/${arch}-unknown-linux-gnu/rustup-init"; \
    echo "$sha  /tmp/rustup-init" | sha256sum -c -; \
    chmod +x /tmp/rustup-init; \
    /tmp/rustup-init -y --no-modify-path --profile minimal --default-toolchain "$RUST_TOOLCHAIN"; \
    rm /tmp/rustup-init
ADD --checksum=sha256:${RESVG_SHA256} \
    https://github.com/linebender/resvg/releases/download/v${RESVG_VERSION}/resvg-${RESVG_VERSION}.tar.xz /build/resvg.tar.xz
WORKDIR /build
RUN tar xJf resvg.tar.xz --strip-components=1 && rm resvg.tar.xz
RUN ~/.cargo/bin/cargo build --release --offline --locked -p resvg-capi --no-default-features --features text,system-fonts \
    && strip target/release/libresvg.so

# ─── Server ───────────────────────────────────────────────────────────────────
FROM --platform=$BUILDPLATFORM eclipse-temurin:25-jdk@sha256:a3004be8af9de358fb952d3535a3c3475d16d32430b9dff29f91a6fb8f9c8677 AS server
WORKDIR /build
COPY gradlew settings.gradle.kts build.gradle.kts gradle.properties ./
COPY gradle gradle
COPY core/build.gradle.kts core/
COPY docker/build.gradle.kts docker/
# included by settings.gradle.kts: their build file is enough
COPY lambda/build.gradle.kts lambda/
COPY lambda/common/build.gradle.kts lambda/common/
COPY lambda/feeds/build.gradle.kts lambda/feeds/
COPY lambda/mcp/build.gradle.kts lambda/mcp/
COPY lambda/bot/build.gradle.kts lambda/bot/
COPY mastodon-bot/build.gradle.kts mastodon-bot/
COPY tools/boundaries/build.gradle.kts tools/boundaries/
COPY tools/station-names/build.gradle.kts tools/station-names/
# the Gradle distribution and the dependencies of the server in a layer of their own, which only the build files
# change: reused from the cache of the CI (ci.yml) when only the sources change
RUN ./gradlew --no-daemon --console=plain :docker:resolveInstallDistDependencies
COPY core core
COPY docker/src docker/src
# the Mastodon bot (docs/MASTODON-BOT.md), answering in HTTP mode
COPY mastodon-bot/src/main mastodon-bot/src/main
# the texts of the views, also those of the images (core/build.gradle.kts)
COPY ui/src/shared/locales ui/src/shared/locales
# the pictograms of the SNCF boards, also drawn by the images (core/build.gradle.kts)
COPY ui/src/shared/sncf ui/src/shared/sncf
COPY web/public/logo.svg web/public/logo-128.png web/public/
# the titles of the pages /v: the texts of the web viewer (core/build.gradle.kts)
COPY web/src/locales web/src/locales
COPY --from=ui /build/ui/dist ui/dist
ARG VERSION_NAME=main-SNAPSHOT
# the views are bundled by the ui stage: no npm in this stage
RUN ./gradlew --no-daemon --console=plain :docker:installDist -x :core:npmInstall -x :core:buildUi \
    -PVERSION_NAME="$VERSION_NAME"
# readable by the unprivileged user of the runtime image
RUN chmod -R a+rX docker/build/install/motis-mcp-app

# ─── Java runtime (jlink) ─────────────────────────────────────────────────────
# Only the modules of the JDK used by the server (jdeps): a runtime of ~70 MB instead of the full JRE. Temurin ships no
# jmods, jlink links the runtime it runs on: this stage runs on the target platform.
FROM eclipse-temurin:25-jdk@sha256:a3004be8af9de358fb952d3535a3c3475d16d32430b9dff29f91a6fb8f9c8677 AS jre
# jdk.localedata: the dates of the images in their languages (render/Messages.kt), English only otherwise
RUN jlink --add-modules java.base,java.desktop,java.instrument,java.logging,java.management,java.naming,jdk.unsupported,jdk.localedata \
    --include-locales=cs,da,de,el,en,es,fi,fr,hu,it,nb,nl,pl,pt,pt-PT,ro,ru,sv,tr,uk \
    --strip-debug --no-man-pages --no-header-files --compress=zip-6 --output /opt/jre
# checked with this runtime: a French date ("sam. 5 déc.", not "Dec 5, Sat")
RUN printf '%s\n' 'public class LocaleCheck { public static void main(String[] a) { System.out.println(java.time.LocalDate.of(2026, 12, 5)' \
      '.format(java.time.format.DateTimeFormatter.ofLocalizedPattern("MMMEd").withLocale(java.util.Locale.FRENCH))); } }' > /tmp/LocaleCheck.java \
    && javac -d /tmp /tmp/LocaleCheck.java \
    && /opt/jre/bin/java -cp /tmp LocaleCheck | grep -q '^sam\. 5 d' \
    && rm /tmp/LocaleCheck.java /tmp/LocaleCheck.class

# ─── Runtime ──────────────────────────────────────────────────────────────────
FROM debian:trixie-slim@sha256:8aa5a7bf5a1955bddbe7d74fcdd0b91ab30e74362a8b73af672b0481b35b44a0
ARG VERSION_NAME=main-SNAPSHOT
LABEL org.opencontainers.image.title="motis-mcp-app" \
      org.opencontainers.image.description="MCP App to explore the public transport data of a MOTIS server (Transitous)" \
      org.opencontainers.image.source="https://github.com/Litote/motis-mcp-app" \
      org.opencontainers.image.licenses="AGPL-3.0-or-later" \
      org.opencontainers.image.version="$VERSION_NAME" \
      io.modelcontextprotocol.server.name="org.litote/motis-mcp-app"
ENV JAVA_HOME=/opt/java
ENV PATH="$JAVA_HOME/bin:$PATH"
COPY --from=jre /opt/jre /opt/java
COPY --from=server /build/docker/build/install/motis-mcp-app /opt/motis-mcp-app
COPY --from=resvg /build/target/release/libresvg.so /opt/motis-mcp-app/lib/libresvg.so
ENV MOTIS_RESVG_LIBRARY=/opt/motis-mcp-app/lib/libresvg.so
# AOT cache (JEP 483, 514, 515): the classes loaded and linked, and the profiles of a training run, at the start of the
# server (stdio: initialize, the tools, the views). Built with the runtime and the jars of this image: they must not
# change after.
COPY docker/aot-training.jsonl /tmp/aot-training.jsonl
RUN MOTIS_APP_CONTACT=aot-training JAVA_OPTS="-XX:AOTCacheOutput=/opt/motis-mcp-app/server.aot" \
      /opt/motis-mcp-app/bin/motis-mcp-app --stdio < /tmp/aot-training.jsonl > /dev/null \
    && rm /tmp/aot-training.jsonl && chmod a+r /opt/motis-mcp-app/server.aot
ENV JAVA_OPTS="-XX:AOTCache=/opt/motis-mcp-app/server.aot"
# the configurations of the Mastodon bots (MOTIS_BOT_CONFIG_DIR), written by "motis-mcp-app enroll": a named volume there
# takes its owner, the enrolment writes them as nobody and the server reads them back, the secrets not on the host
RUN mkdir -p /var/lib/motis-bots && chown nobody /var/lib/motis-bots && chmod 700 /var/lib/motis-bots
USER nobody
EXPOSE 3001
ENTRYPOINT ["/opt/motis-mcp-app/bin/motis-mcp-app"]
CMD ["--stdio"]
