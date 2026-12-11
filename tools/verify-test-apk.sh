#!/usr/bin/env bash
# Verification contract for the single optimized private distribution APK.
set -euo pipefail
apk=${1:?APK path required}
dest=${2:?artifact destination required}
test -s "$apk"
test -s app/build/outputs/mapping/germanstoreDebug/mapping.txt
tools="$ANDROID_HOME/build-tools/36.0.0"
"$tools/apksigner" verify --verbose "$apk"
"$tools/zipalign" -c -P 16 4 "$apk"
badging=$("$tools/aapt" dump badging "$apk")
grep -F "package: name='it.cpeb.webaa.upstreamtest'" <<< "$badging"
if grep -Fq 'application-debuggable' <<< "$badging"; then
  echo '::error::Battery acceptance APK must not be debuggable.'
  exit 1
fi
# A core-only build must not be published as a PR29 successor.
if ! grep -F "launchable-activity: name='it.cpeb.teslaa.session.SessionDashboardActivity'" <<< "$badging"; then
  echo "::error::Product APK withheld: the PR29 dashboard is not the launcher."
  exit 1
fi
# Resolve compiled resource names, not ZIP paths shortened by AAPT2.
"$tools/aapt2" dump resources "$apk" > "$RUNNER_TEMP/webaa-resources.txt"
python3 - "$apk" "$RUNNER_TEMP/webaa-resources.txt" <<'PY'
import pathlib, re, sys, zipfile
resources = {}
current = None
for line in pathlib.Path(sys.argv[2]).read_text().splitlines():
    entry = re.fullmatch(r'\s*resource (0x[0-9a-fA-F]+) (\w+/\S+)\s*', line)
    if entry:
        current = entry[2]
        continue
    file = re.fullmatch(r'\s*\(\) \(file\) (\S+)(?: type=\S+)?\s*', line)
    if current and file:
        value = file[1]
        if current in resources and resources[current] != value:
            raise RuntimeError(f'Ambiguous default resource: {current}')
        resources[current] = value
root = pathlib.Path('app/build/generated')
with zipfile.ZipFile(sys.argv[1]) as archive:
    for name in ('aa_cert', 'server'):
        resource = resources['raw/' + name]
        expected = root / 'webaa-identities/res/raw' / (name + '.p12')
        if archive.read(resource) != expected.read_bytes():
            raise RuntimeError(f'Packaged identity mismatch: raw/{name}')
        print(f'Verified packaged raw/{name}')
PY
test -s app/src/main/res/layout/activity_session_dashboard.xml
test -s app/src/main/java/it/cpeb/teslaa/session/SessionRuntime.java
test -s app/src/main/java/it/cpeb/teslaa/session/SessionController.java
mkdir -p "$(dirname "$dest")"
cp "$apk" "$dest"
(cd "$(dirname "$dest")" && sha256sum "$(basename "$dest")" > SHA256SUMS)
if [ -n "${GITHUB_STEP_SUMMARY:-}" ]; then cat "$(dirname "$dest")/SHA256SUMS" >> "$GITHUB_STEP_SUMMARY"; fi
