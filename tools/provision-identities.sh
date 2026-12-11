#!/usr/bin/env bash
# Private compatibility build only; no key contents are written to logs or Git.
set -euo pipefail
umask 077
cd "$(dirname "$0")/.."
out=app/build/generated/webaa-identities/res/raw
mkdir -p "$out"
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
fetch() {
  curl --fail --silent --show-error --proto '=https' --tlsv1.2 --connect-timeout 10 --max-time 30 --output "$2" "$1"
}
if [[ -n "${WEBAA_AA_P12:-}" ]]; then
  cp "$WEBAA_AA_P12" "$tmp/aa_cert.p12"
else
  revision=9bf6adf933665dee26532201719fac14a047ccf1
  source="https://raw.githubusercontent.com/opencardev/aasdk/$revision/cert"
  fetch "$source/headunit.crt" "$tmp/headunit.crt"
  fetch "$source/headunit.key" "$tmp/headunit.key"
  [[ "$(git hash-object "$tmp/headunit.crt")" == 45ad6cc4fd9fe202fa4e83c98bcc214f11b7332e ]]
  [[ "$(git hash-object "$tmp/headunit.key")" == c2b2666a80217d4c1d64d8a9fe85ac39a62016ce ]]
  openssl pkcs12 -export -in "$tmp/headunit.crt" -inkey "$tmp/headunit.key" -name headunit -out "$tmp/aa_cert.p12" -passout pass:webaa
fi
if [[ -n "${WEBAA_BROWSER_P12:-}" ]]; then
  cp "$WEBAA_BROWSER_P12" "$tmp/server.p12"
else
  fetch https://cert.androidwheels.com/ "$tmp/server.p12"
fi
for file in aa_cert.p12 server.p12; do
  [[ -s "$tmp/$file" ]]
  mv "$tmp/$file" "$out/$file"
done
echo "WebAA private test identities provisioned; Gradle verifies validity, key match and browser hostname."
