#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."

fail=0

echo "==> Checking tracked files for binaries/secrets..."
bad_files=$(git ls-files | grep -E '(\.(apk|aab|jks|keystore|key|pem|crt|p12|pfx|tar\.gz|pyc|so)$|^dist/|^desktop/ui/phonecam$|^desktop/native/phonecam-client$|^desktop/native/phonecam-webrtc$|(^|/)local\.properties$|(^|/)\.env(\.|$))' || true)
if [[ -n "$bad_files" ]]; then
    echo "ERROR: disallowed tracked files detected:" >&2
    echo "$bad_files" >&2
    fail=1
fi

echo "==> Checking tracked files for private keys / tokens / local paths..."
if git grep -nE '(BEGIN [A-Z ]*PRIVATE KEY|gho_[A-Za-z0-9]{20,}|ghp_[A-Za-z0-9]{20,}|AKIA[0-9A-Z]{16}|/home/sharad|RZGL31JFBPY|10\.159\.91\.)' -- ':!scripts/check-repo.sh' ; then
    echo "ERROR: sensitive pattern found in tracked files." >&2
    fail=1
fi

echo "==> Checking executable bits on scripts..."
for script in install.sh desktop/build desktop/bundle desktop/run desktop/add-launcher desktop/wgpu-cc desktop/native/build-client android/gradlew scripts/check-repo.sh; do
    if [[ -e "$script" && ! -x "$script" ]]; then
        echo "ERROR: $script is not executable." >&2
        fail=1
    fi
done

echo "==> Checking file sizes of tracked files (>1 MB)..."
while IFS= read -r file; do
    [[ -f "$file" ]] || continue
    size=$(stat -c%s "$file")
    if (( size > 1048576 )); then
        echo "ERROR: tracked file exceeds 1 MB: $file ($size bytes)" >&2
        fail=1
    fi
done < <(git ls-files)

if (( fail != 0 )); then
    exit 1
fi
echo "OK: repo hygiene checks passed."
