#!/usr/bin/env bash
# Fingerprint of the configuration of infra/bootstrap/: the SHA-256 of the lines "<SHA-256 of a .tf file>  <its name>",
# in the byte order of the names. bootstrap/ computes the same (local.bootstrap_fingerprint) and keeps the one of its
# last apply in the state bucket (bootstrap.sha256); the deploys compare them (deploy-lambda.yml).
# Usage: bootstrap-fingerprint.sh            the fingerprint of the files of the checkout
#        bootstrap-fingerprint.sh <bucket>   checks it against the one applied, kept in the state bucket <bucket>
set -euo pipefail

cd "$(dirname "$0")/../bootstrap"
fingerprint=$(
  printf '%s\n' *.tf | LC_ALL=C sort | while read -r file; do
    printf '%s  %s\n' "$(sha256sum "$file" | cut -d' ' -f1)" "$file"
  done | sha256sum | cut -d' ' -f1
)
if [[ $# -eq 0 ]]; then
  echo "$fingerprint"
  exit 0
fi

applied=$(aws s3 cp "s3://$1/bootstrap.sha256" - 2>/dev/null || echo "none")
if [[ "$applied" != "$fingerprint" ]]; then
  echo "::error::infra/bootstrap/ changed since its last apply (applied: $applied, here: $fingerprint): run \`make bootstrap\` (docs/AWS-DEPLOYMENT.md) before the deploy."
  exit 1
fi
echo "infra/bootstrap/ applied ($fingerprint)."
