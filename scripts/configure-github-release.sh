#!/usr/bin/env bash
set -euo pipefail

if [[ $# -lt 2 || $# -gt 3 ]]; then
  echo "Usage: $0 OWNER/REPO KEYSTORE [SPEN_LIBS_DIRECTORY]" >&2
  exit 2
fi

repo="$1"
keystore="$2"
spen_libs="${3:-}"
test -r "$keystore"
gh api "repos/$repo/actions/secrets/public-key" --silent

read -r -p "Signing key alias: " key_alias
read -r -s -p "Keystore password: " store_password
printf '\n'
read -r -s -p "Key password (Enter to reuse the keystore password): " key_password
printf '\n'
key_password="${key_password:-$store_password}"
test -n "$key_alias" && test -n "$store_password"

if [[ -n "$spen_libs" ]]; then
  temp="$(mktemp -d)"
  trap 'rm -rf "$temp"' EXIT
  zip -j -q "$temp/spen.zip" "$spen_libs/sdk-v1.0.0.jar" "$spen_libs/spenremote-v1.0.1.jar"
  base64 < "$temp/spen.zip" | tr -d '\n' | gh secret set SPEN_SDK_BASE64 --repo "$repo"
fi

base64 < "$keystore" | tr -d '\n' | gh secret set ANDROID_KEYSTORE_BASE64 --repo "$repo"
printf '%s' "$store_password" | gh secret set ANDROID_KEYSTORE_PASSWORD --repo "$repo"
printf '%s' "$key_alias" | gh secret set ANDROID_KEY_ALIAS --repo "$repo"
printf '%s' "$key_password" | gh secret set ANDROID_KEY_PASSWORD --repo "$repo"
