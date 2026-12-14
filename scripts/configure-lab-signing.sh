#!/usr/bin/env bash
set -euo pipefail
umask 077
repo=bjendaik/DexAdvancedLab
gh auth status
existing="$(gh secret list --repo "$repo")"
if grep -Eq '^LAB_(KEYSTORE_BASE64|KEYSTORE_PASSWORD|KEY_ALIAS|KEY_PASSWORD)[[:space:]]' <<< "$existing"; then
  echo 'Lab secrets already exist. Refusing to replace existing credentials.' >&2; exit 1
fi
variables="$(gh variable list --repo "$repo")"
if grep -Eq '^LAB_SIGNER_SHA256[[:space:]]' <<< "$variables"; then
  echo 'Lab signer fingerprint already exists. Restore that key instead of replacing it.' >&2; exit 1
fi
dir="$HOME/.dexadvanced-lab-signing"
mkdir -p "$dir"
key="$dir/lab.p12"
[[ ! -e "$key" ]] || { echo "Existing key at $key; refusing replacement." >&2; exit 1; }
printf 'Create and back up a NEW key only for %s. Continue? [y/N] ' "$repo"
read -r answer
[[ "$answer" == y || "$answer" == Y ]] || exit 1
read -r -s -p 'New Lab signing password (at least 16 characters): ' LAB_PASSWORD; echo
[[ ${#LAB_PASSWORD} -ge 16 ]] || { echo 'Password too short'; exit 1; }
export LAB_PASSWORD
trap 'unset LAB_PASSWORD' EXIT
keytool -genkeypair -storetype PKCS12 -keystore "$key" -alias labtest -keyalg RSA -keysize 3072 -validity 10000 -dname 'CN=DexAdvancedLab' -storepass:env LAB_PASSWORD -keypass:env LAB_PASSWORD
fingerprint="$(keytool -exportcert -keystore "$key" -alias labtest -storepass:env LAB_PASSWORD | openssl dgst -sha256 -r | awk '{print $1}')"
[[ "$fingerprint" =~ ^[a-f0-9]{64}$ ]]
gh variable set LAB_SIGNER_SHA256 --repo "$repo" --body "$fingerprint"
base64 < "$key" | tr -d '\r\n' | gh secret set LAB_KEYSTORE_BASE64 --repo "$repo"
printf '%s' "$LAB_PASSWORD" | gh secret set LAB_KEYSTORE_PASSWORD --repo "$repo"
printf '%s' labtest | gh secret set LAB_KEY_ALIAS --repo "$repo"
printf '%s' "$LAB_PASSWORD" | gh secret set LAB_KEY_PASSWORD --repo "$repo"
echo "Public certificate SHA-256: $fingerprint"
echo "Back up $key and its password securely. Never commit the file."
