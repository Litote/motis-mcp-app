# syntax=docker/dockerfile:1

# libresvg.so: the C API of resvg (crate resvg-capi), which rasterizes the SVG images of the server (render/Resvg.kt).
#
#   docker build --platform linux/arm64 --output type=local,dest=native/build/arm64 native/resvg
#
# Built for the platform of the build (--platform), the one of the Lambda or of the Docker image, on Amazon Linux 2023:
# the library needs the glibc it is linked with or a newer one, and the glibc of the Lambda runtime (provided.al2023,
# 2.34) is older than the one of Debian trixie (the runtime image of the Dockerfile).
#
# From the release archive of resvg, its dependencies vendored (no network for cargo), with SVG text, without SVGZ nor
# raster images. The C API needs the system-fonts feature with the text, but the server never loads the system fonts (it
# loads its own): the feature only adds the code of the search, no library.
FROM amazonlinux:2023.12.20261127.0@sha256:3d8551cc614021b91b8079a8924cc32b8e95c556da686740db2ac38dec438987 AS build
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

FROM scratch
COPY --from=build /build/target/release/libresvg.so /build/LICENSE-MIT /build/LICENSE-APACHE /
