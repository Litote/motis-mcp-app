#!/usr/bin/env bash
# Updates the versions that Dependabot does not follow:
# - the build of libresvg (ARGs and checksums of its build stage): rustup and its checksums, the Rust toolchain, resvg and
#   the checksum of its archive, in both Dockerfiles that build it (Dockerfile, native/resvg/Dockerfile), kept in step.
#   Their base image (FROM) is updated by Dependabot.
# mcp-publisher, the CLI of the MCP registry, is updated in its action of Litote/ci.
#
# Run by update-versions.yml of Litote/ci (.github/workflows/unmanaged-versions.yml), which gives UPDATE_VERSIONS_LIB:
# latest_release takes the highest stable release published COOLDOWN_DAYS ago at least (as the cooldown of Dependabot).
# The GitHub API is called with gh (GH_TOKEN in the workflow). Prints one line per change ("resvg 0.50.0 → 0.51.0"),
# nothing when all is up to date. Not the workflows: the token of the pull request cannot change them (DynamoDB Local of
# the workflows is in .github/dynamodb-local/Dockerfile, for Dependabot).
#
# Usage, outside the workflow: UPDATE_VERSIONS_LIB=<the lib of update-versions.yml> COOLDOWN_DAYS=7 \
#   .github/scripts/update-versions.sh
set -euo pipefail

[[ -n "${UPDATE_VERSIONS_LIB:-}" ]] || { echo "error: UPDATE_VERSIONS_LIB is not set (see update-versions.yml)" >&2; exit 1; }
# shellcheck source=/dev/null
source "$UPDATE_VERSIONS_LIB"

root=$(cd "$(dirname "$0")/../.." && pwd)
files=("$root/Dockerfile" "$root/native/resvg/Dockerfile")
cutoff=$(date -u -d "-${COOLDOWN_DAYS} days" +%s)

fail() {
  echo "error: $*" >&2
  exit 1
}

# value of an ARG, once in each file and the same in both
current() {
  local file values
  for file in "${files[@]}"; do
    [[ $(grep -cE "^ARG $1=" "$file") -eq 1 ]] || fail "ARG $1 is missing or repeated in $file"
  done
  values=$(sed -nE "s/^ARG $1=(.*)$/\1/p" "${files[@]}" | sort -u)
  [[ $(wc -l <<< "$values") -eq 1 ]] || fail "ARG $1 differs between ${files[*]}"
  echo "$values"
}

set_arg() {
  sed -i -E "s|^ARG $1=.*$|ARG $1=$2|" "${files[@]}"
}

check_version() {
  [[ "$1" =~ ^[0-9]+\.[0-9]+\.[0-9]+$ ]] || fail "unexpected version '$1'"
}

check_sha256() {
  [[ "$1" =~ ^[0-9a-f]{64}$ ]] || fail "unexpected sha256 '$1'"
}

old_enough() {
  [[ $(date -u -d "$1" +%s) -le $cutoff ]]
}

# ─── rustup ───────────────────────────────────────────────────────────────────
rustup_current=$(current RUSTUP_VERSION)
rustup_latest=$(curl -fsSL https://static.rust-lang.org/rustup/release-stable.toml | sed -nE "s/^version = '(.*)'$/\1/p")
check_version "$rustup_latest"
if newer "$rustup_latest" "$rustup_current"; then
  # rustup has tags but no GitHub release: the date of the commit of the tag
  rustup_date=$(gh api "repos/rust-lang/rustup/commits/$rustup_latest" --jq .commit.committer.date)
  if old_enough "$rustup_date"; then
    for arch in x86_64 aarch64; do
      sha=$(curl -fsSL "https://static.rust-lang.org/rustup/archive/$rustup_latest/$arch-unknown-linux-gnu/rustup-init.sha256" |
        cut -d' ' -f1)
      check_sha256 "$sha"
      # each file: a grep of both would succeed with one of them only, the other left with the old checksum
      for file in "${files[@]}"; do
        grep -qE "^ +$arch\) sha=[0-9a-f]{64} ;;" "$file" || fail "checksum of rustup-init ($arch) not found in $file"
      done
      sed -i -E "s|^( +$arch\) sha=)[0-9a-f]{64}( ;;)|\1$sha\2|" "${files[@]}"
    done
    set_arg RUSTUP_VERSION "$rustup_latest"
    echo "rustup $rustup_current → $rustup_latest"
  fi
fi

# ─── Rust toolchain ───────────────────────────────────────────────────────────
rust_current=$(current RUST_TOOLCHAIN)
rust_latest=$(latest_release rust-lang/rust)
check_version "$rust_latest"
if newer "$rust_latest" "$rust_current"; then
  set_arg RUST_TOOLCHAIN "$rust_latest"
  echo "Rust $rust_current → $rust_latest"
fi

# ─── resvg ────────────────────────────────────────────────────────────────────
resvg_current=$(current RESVG_VERSION)
current RESVG_SHA256 > /dev/null
resvg_tag=$(latest_release linebender/resvg)
resvg_latest=${resvg_tag#v}
check_version "$resvg_latest"
if newer "$resvg_latest" "$resvg_current"; then
  sha=$(curl -fsSL "https://github.com/linebender/resvg/releases/download/v$resvg_latest/resvg-$resvg_latest.tar.xz" |
    sha256sum | cut -d' ' -f1)
  check_sha256 "$sha"
  set_arg RESVG_VERSION "$resvg_latest"
  set_arg RESVG_SHA256 "$sha"
  echo "resvg $resvg_current → $resvg_latest"
fi

