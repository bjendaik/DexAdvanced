#!/usr/bin/env bash
set -euo pipefail
umask 077
mkdir -p dist
work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT
key="$work/lab.p12"
mode=temporary
if [[ -n "$LAB_KEYSTORE_BASE64$LAB_KEYSTORE_PASSWORD$LAB_KEY_ALIAS$LAB_KEY_PASSWORD$LAB_SIGNER_SHA256" ]]; then
  if [[ -z "$LAB_KEYSTORE_BASE64" || -z "$LAB_KEYSTORE_PASSWORD" || -z "$LAB_KEY_ALIAS" || -z "$LAB_KEY_PASSWORD" || ! "$LAB_SIGNER_SHA256" =~ ^[a-f0-9]{64}$ ]]; then
    echo "::error::Configure all four Lab secrets AND the pinned public fingerprint, or none."
    exit 1
  fi
  printf '%s' "$LAB_KEYSTORE_BASE64" | base64 --decode > "$key"
  mode=persistent
  if [[ -z "${LAB_SPEN_SDK_DIR:-}" ]]; then
    echo "::error::A fixed-signature Lab build must include S Pen. Configure SPEN_SDK_BASE64."
    exit 1
  fi
else
  echo "::notice::No fixed Lab signing key configured; building an isolated trial artifact."
  LAB_KEYSTORE_PASSWORD=android
  LAB_KEY_PASSWORD=android
  LAB_KEY_ALIAS=labtest
  keytool -genkeypair -storetype PKCS12 -keystore "$key" -alias "$LAB_KEY_ALIAS" -storepass android -keypass android -keyalg RSA -keysize 2048 -validity 3650 -dname 'CN=DexAdvancedLab temporary test key'
fi
printf '%s' "$LAB_KEYSTORE_PASSWORD" > "$work/store-pass"
printf '%s' "$LAB_KEY_PASSWORD" > "$work/key-pass"
unset LAB_KEYSTORE_BASE64 LAB_KEYSTORE_PASSWORD LAB_KEY_PASSWORD
bundletool="$work/bundletool.jar"
curl -fL --retry 3 https://github.com/google/bundletool/releases/download/1.18.1/bundletool-all-1.18.1.jar -o "$bundletool"
printf '%s\n' '{"supportedAbis":["arm64-v8a"],"supportedLocales":["vi","en"],"screenDensity":480,"sdkVersion":35}' > "$work/device.json"
tools="$ANDROID_HOME/build-tools/35.0.0"
build="$GITHUB_SHA-$GITHUB_RUN_ID-$GITHUB_RUN_ATTEMPT"
build_mode="${BUILD_MODE:-base}"
target_base="${TARGET_BASE_BUILD_ID:-}"
module_id="${MODULE_ID:-}"
code="$(sed -n 's/^hostVersionCode=//p' lab-version.properties)"
version="$(sed -n 's/^hostVersionName=//p' lab-version.properties)"
ids="$(sed -n 's/^moduleIds=//p' lab-version.properties)"
IFS=, read -r -a module_ids <<< "$ids"
if [[ -n "${LAB_SPEN_SDK_DIR:-}" ]]; then module_ids+=(spen); fi
id="$build"
verify_splits=(base "${module_ids[@]}")
fetch_optional_ota_file() {
  local url="$1"
  local dest="$2"
  local http_code
  http_code="$(curl -sS --retry 3 -o "$dest" -w '%{http_code}' "$url")"
  if [[ "$http_code" == "200" ]]; then
    return 0
  elif [[ "$http_code" == "404" ]]; then
    rm -f "$dest"
    return 0
  else
    rm -f "$dest"
    echo "::error::Failed to fetch OTA metadata ($http_code): $url"
    exit 1
  fi
}

fetch_ota_context() {
  local ota_url="https://raw.githubusercontent.com/bjendaik/DexAdvanced/ota-catalog/module-updates/$target_base"
  mkdir -p "$work/target/ota"
  for meta_file in index.json dev-index.json resource-package-ids.json; do
    fetch_optional_ota_file "$ota_url/$meta_file" "$work/target/ota/$meta_file"
  done
  local apk_list
  apk_list="$(python3 - "$work/target/ota" <<'PY'
import json, pathlib, sys
ota = pathlib.Path(sys.argv[1])
seen = set()
for idx_name in ("index.json", "dev-index.json"):
    p = ota / idx_name
    if not p.is_file():
        continue
    data = json.loads(p.read_text(encoding="utf-8"))
    for mod in data.get("modules", []):
        sha = mod.get("sha256", "")
        fname = mod.get("filename", "")
        if sha and fname and (sha, fname) not in seen:
            seen.add((sha, fname))
            print(f"{sha}\t{fname}")
PY
)"
  while IFS=$'\t' read -r sha fname; do
    [[ -z "$sha" || -z "$fname" ]] && continue
    mkdir -p "$work/target/ota/$sha"
    curl -fsS --retry 3 "$ota_url/$sha/$fname" -o "$work/target/ota/$sha/$fname"
  done <<< "$apk_list"
}

if [[ "$build_mode" == module-only ]]; then
  if [[ "$mode" != persistent || ! "$target_base" =~ ^[a-f0-9]{40}-[0-9]{1,20}-[0-9]{1,10}(-upgrade)?$ ||
        ! "$module_id" =~ ^[a-z][a-z0-9_]{0,39}$ || " ${module_ids[*]} " != *" $module_id "* ]]; then
    echo "::error::Module-only builds require persistent signing, a valid target Base build ID, and one configured module ID."
    exit 1
  fi
  id="$target_base"
  verify_splits=(base "$module_id")
  mkdir -p "$work/target" "$work/candidate"
  target_url="https://raw.githubusercontent.com/bjendaik/DexAdvanced/ota-catalog/catalog/$target_base"
  for filename in catalog.json DexAdvanced-base.apk "DexAdvanced-$module_id.apk"; do
    curl -fsS --retry 3 "$target_url/$filename" -o "$work/target/$filename"
  done
  for existing in $(python3 -c 'import json,sys; print(" ".join(m["id"] for m in json.load(open(sys.argv[1]))["modules"]))' "$work/target/catalog.json"); do
    if [[ ! -f "$work/target/DexAdvanced-$existing.apk" ]]; then
      curl -fsS --retry 3 "$target_url/DexAdvanced-$existing.apk" -o "$work/target/DexAdvanced-$existing.apk"
    fi
  done
  fetch_ota_context
elif [[ "$build_mode" == add-module ]]; then
  if [[ "$mode" != persistent || ! "$target_base" =~ ^[a-f0-9]{40}-[0-9]{1,20}-[0-9]{1,10}(-upgrade)?$ ||
        ! "$module_id" =~ ^[a-z][a-z0-9_]{0,39}$ || "$module_id" == base || " ${module_ids[*]} " == *" $module_id "* || ! -f "$module_id/module.json" ]]; then
    echo "::error::Add-module builds require persistent signing, a valid target Base build ID, and a new module ID not bundled in Base."
    exit 1
  fi
  id="$target_base"
  module_ids+=("$module_id")
  verify_splits=(base "${module_ids[@]}")
  mkdir -p "$work/target" "$work/candidate"
  target_url="https://raw.githubusercontent.com/bjendaik/DexAdvanced/ota-catalog/catalog/$target_base"
  curl -fsS --retry 3 "$target_url/catalog.json" -o "$work/target/catalog.json"
  curl -fsS --retry 3 "$target_url/DexAdvanced-base.apk" -o "$work/target/DexAdvanced-base.apk"
  for existing in $(python3 -c 'import json,sys; print(" ".join(m["id"] for m in json.load(open(sys.argv[1]))["modules"]))' "$work/target/catalog.json"); do
    curl -fsS --retry 3 "$target_url/DexAdvanced-$existing.apk" -o "$work/target/DexAdvanced-$existing.apk"
  done
  fetch_ota_context
elif [[ "$build_mode" != base ]]; then
  echo "::error::Unknown modular build mode: $build_mode"
  exit 1
fi
  folder="dist"
  if [[ "$build_mode" == module-only || "$build_mode" == add-module ]]; then folder="$work/candidate"; fi
  mkdir -p "$folder"
  gradle_args=(--no-daemon --build-cache --console=plain "-PlabBuildId=$id" -PincludeMockModules=false)
  if [[ "$build_mode" == module-only || "$build_mode" == add-module ]]; then
    gradle_args+=("-PlabTargetBaseCatalogFile=$work/target/catalog.json")
  fi
  if [[ "$build_mode" == add-module ]]; then
    resolved_package_id="$(python3 scripts/lab-catalog.py resolve-package-id "$work/target" "$target_base" "$module_id" "$tools/aapt2")"
    echo "::notice::Resolved deterministic resource package ID for $module_id on $target_base: $resolved_package_id"
    gradle_args+=("-PlabAddModuleId=$module_id" "-PlabAddModulePackageId=$resolved_package_id")
  fi
  gradle "${gradle_args[@]}" :app:bundleRelease
  java -jar "$bundletool" build-apks --bundle=app/build/outputs/bundle/release/app-release.aab --output="$work/$code.apks" --device-spec="$work/device.json" --ks="$key" --ks-key-alias="$LAB_KEY_ALIAS" --ks-pass="file:$work/store-pass" --key-pass="file:$work/key-pass"
   python3 - "$work/$code.apks" "$folder" "${#module_ids[@]}" "${verify_splits[@]}" <<'PY'
import pathlib,sys,zipfile
with zipfile.ZipFile(sys.argv[1]) as z:
    names=[n for n in z.namelist() if n.endswith(".apk")]
    assert len(names)==int(sys.argv[3])+1,names
    for id in sys.argv[4:]:
        found=[n for n in names if pathlib.PurePosixPath(n).name==id+"-master.apk"]
        assert len(found)==1,names
        pathlib.Path(sys.argv[2],"DexAdvanced-"+id+".apk").write_bytes(z.read(found[0]))
PY
  signer=""
   for split in "${verify_splits[@]}"; do
    apk="$folder/DexAdvanced-$split.apk"
    "$tools/aapt2" dump badging "$apk" > "$work/badging"
     grep -F "package: name='com.dexadvanced.app' versionCode='$code' versionName='$version'" "$work/badging"
     if grep -F 'application-debuggable' "$work/badging"; then exit 1; fi
    if [[ "$split" == base ]]; then
      grep -F 'launchable-activity:' "$work/badging"
    else
      grep -F "split='$split'" "$work/badging"
      if grep -F 'launchable-activity:' "$work/badging"; then exit 1; fi
    fi
    "$tools/apksigner" verify --print-certs "$apk" > "$work/cert"
    actual="$(sed -n 's/^Signer #1 certificate SHA-256 digest: //p' "$work/cert")"
    [[ "$actual" =~ ^[a-f0-9]{64}$ ]]
    [[ "$(grep -Ec '^Signer #[0-9]+ certificate SHA-256 digest:' "$work/cert")" == 1 ]]
    if [[ -z "$signer" ]]; then signer="$actual"; else [[ "$signer" == "$actual" ]]; fi
  done
  if [[ "$mode" == persistent ]]; then [[ "$signer" == "$LAB_SIGNER_SHA256" ]]; fi
if [[ "$build_mode" == module-only || "$build_mode" == add-module ]]; then
  for existing in "$work/target"/DexAdvanced-*.apk; do
    "$tools/apksigner" verify --print-certs "$existing" > "$work/cert"
    [[ "$(grep -Ec '^Signer #[0-9]+ certificate SHA-256 digest:' "$work/cert")" == 1 ]]
    grep -Fx "Signer #1 certificate SHA-256 digest: $signer" "$work/cert"
  done
  cp "$folder/DexAdvanced-$module_id.apk" dist/
  extra_flags=()
  if [[ "$build_mode" == add-module ]]; then extra_flags+=(--add); fi
  python3 scripts/lab-catalog.py generate-module dist "$folder/DexAdvanced-base.apk" "$work/target" \
    "$target_base" "$module_id" "$signer" "$tools/aapt2" "${extra_flags[@]}"
else
  python3 scripts/lab-catalog.py generate "$folder" "$id" "$signer" "$mode"
fi
mapping=app/build/outputs/mapping/release/mapping.txt
if [[ "$build_mode" == base && -s "$mapping" ]]; then
  mkdir -p "dist/mapping/$build"
  cp "$mapping" "dist/mapping/$build/mapping.txt"
fi
printf 'Signing mode: %s\nSigner SHA-256: %s\nCommit: %s\nBuild ID: %s\n' "$mode" "$signer" "$GITHUB_SHA" "$build" > dist/BUILD-INFO.txt
if [[ "$build_mode" == module-only || "$build_mode" == add-module ]]; then
  printf 'Module: %s\nMode: %s\nTarget Base build ID: %s\n' "$module_id" "$build_mode" "$target_base" >> dist/BUILD-INFO.txt
fi
(cd dist && sha256sum *.apk > SHA256SUMS.txt)
