#!/usr/bin/env bash
# Turns the FILTER_SIGNING_KEY secret (base64 of an Ed25519 PEM private key)
# into the raw hex key the compiler wants, and checks it matches the public
# key the apps ship with. A mismatch would make every phone reject updates.
set -euo pipefail
if [ -z "${FILTER_SIGNING_KEY:-}" ]; then
  echo "::warning::FILTER_SIGNING_KEY not set: the bundle will be built but not published"
  exit 0
fi
pem="$RUNNER_TEMP/filter.pem"
printf '%s' "$FILTER_SIGNING_KEY" | tr -d ' \r\n\t' | base64 -d > "$pem"
# Ed25519 keys in DER form end with the 32-byte seed / public key.
seed=$(openssl pkey -in "$pem" -outform DER | tail -c 32 | od -An -tx1 -v | tr -d ' \n')
pub=$(openssl pkey -in "$pem" -pubout -outform DER | tail -c 32 | od -An -tx1 -v | tr -d ' \n')
rm -f "$pem"
expected=$(tr -d ' \r\n' < core/tartarus-core/keys/bundle_signing.pub)
if [ "$pub" != "$expected" ]; then
  echo "::error::FILTER_SIGNING_KEY doesn't match core/tartarus-core/keys/bundle_signing.pub"
  exit 1
fi
echo "::add-mask::$seed"
echo "TARTARUS_SIGNING_KEY=$seed" >> "$GITHUB_ENV"
echo "Filter signing key loaded and matches the app's public key"
