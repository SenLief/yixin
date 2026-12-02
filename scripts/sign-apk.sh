#!/usr/bin/env bash
set -euo pipefail

cd -- "$(dirname -- "$0")/.."

tag=${1:-}
if [[ $# -ne 1 || ! "$tag" =~ ^v[0-9]+\.[0-9]+\.[0-9]+$ ]]; then
    echo 'Usage: bash scripts/sign-apk.sh vX.Y.Z' >&2
    exit 1
fi

build_tools="${ANDROID_HOME:?Set ANDROID_HOME}/build-tools/35.0.0"
apk=app/build/outputs/apk/release/app-release-unsigned.apk
badging=$("$build_tools/aapt2" dump badging "$apk")
version=$(sed -n "s/^package: .*versionName='\([^']*\)'.*/\1/p" <<< "$badging")
if [[ "$tag" != "v$version" ]]; then
    printf 'Tag %s does not match APK versionName %s\n' "$tag" "$version" >&2
    exit 1
fi

output_dir=app/build/release-artifacts
mkdir -p "$output_dir"

: "${ANDROID_KEYSTORE_BASE64:?Set ANDROID_KEYSTORE_BASE64}"
: "${ANDROID_KEYSTORE_PASSWORD:?Set ANDROID_KEYSTORE_PASSWORD}"
: "${ANDROID_KEY_ALIAS:?Set ANDROID_KEY_ALIAS}"
export ANDROID_KEY_PASSWORD="${ANDROID_KEY_PASSWORD:-$ANDROID_KEYSTORE_PASSWORD}"

work_dir=$(mktemp -d)
trap 'rm -rf -- "$work_dir"' EXIT
printf '%s' "$ANDROID_KEYSTORE_BASE64" | base64 --decode > "$work_dir/release.keystore"

"$build_tools/zipalign" -P 16 -f 4 "$apk" "$work_dir/aligned.apk"
"$build_tools/apksigner" sign --ks "$work_dir/release.keystore" --ks-key-alias "$ANDROID_KEY_ALIAS" \
    --ks-pass env:ANDROID_KEYSTORE_PASSWORD --key-pass env:ANDROID_KEY_PASSWORD \
    --out "$work_dir/signed.apk" "$work_dir/aligned.apk"
verification=$("$build_tools/apksigner" verify --verbose --print-certs "$work_dir/signed.apk")
fingerprint=$(sed -n 's/^Signer #[0-9][0-9]* certificate SHA-256 digest: //p' <<< "$verification")
if [[ "$fingerprint" != "$(< scripts/release-certificate.sha256)" ]]; then
    echo 'APK signing certificate does not match the pinned release certificate.' >&2
    exit 1
fi
printf '%s\n' "$verification"

mv -- "$work_dir/signed.apk" "$output_dir/yixin-android-$version.apk"
