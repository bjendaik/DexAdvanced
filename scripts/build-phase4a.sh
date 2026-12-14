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
else
  LAB_KEYSTORE_PASSWORD=android
  LAB_KEY_PASSWORD=android
  LAB_KEY_ALIAS=labtest
  keytool -genkeypair -storetype PKCS12 -keystore "$key" -alias "$LAB_KEY_ALIAS" -storepass android -keypass android -keyalg RSA -keysize 2048 -validity 3650 -dname 'CN=DexAdvancedLab paired temporary test key'
fi
printf '%s' "$LAB_KEYSTORE_PASSWORD" > "$work/store-pass"
printf '%s' "$LAB_KEY_PASSWORD" > "$work/key-pass"
unset LAB_KEYSTORE_BASE64 LAB_KEYSTORE_PASSWORD LAB_KEY_PASSWORD
bundletool="$work/bundletool.jar"
curl -fL --retry 3 https://github.com/google/bundletool/releases/download/1.18.1/bundletool-all-1.18.1.jar -o "$bundletool"
printf '%s\n' '{"supportedAbis":["arm64-v8a"],"supportedLocales":["vi","en"],"screenDensity":480,"sdkVersion":35}' > "$work/device.json"
tools="$ANDROID_HOME/build-tools/35.0.0"
build="$GITHUB_SHA-$GITHUB_RUN_ID-$GITHUB_RUN_ATTEMPT"
previous_signer=""
for code in 4 5; do
  if [[ "$code" == 4 ]]; then version=0.4.0-alpha; id="$build"; else version=0.4.1-alpha; id="$build-upgrade"; fi
  folder="dist/$version"
  mkdir -p "$folder"
  gradle --no-daemon --console=plain "-PlabVersionCode=$code" "-PlabBuildId=$id" :app:bundleDebug
  java -jar "$bundletool" build-apks --bundle=app/build/outputs/bundle/debug/app-debug.aab --output="$work/$code.apks" --device-spec="$work/device.json" --ks="$key" --ks-key-alias="$LAB_KEY_ALIAS" --ks-pass="file:$work/store-pass" --key-pass="file:$work/key-pass"
  python3 - "$work/$code.apks" "$folder" <<'PY'
import pathlib,sys,zipfile
with zipfile.ZipFile(sys.argv[1]) as z:
    names=[n for n in z.namelist() if n.endswith(".apk")]
    assert len(names)==4,names
    for id in ("base","testmodule","conflictmodule","freemodule"):
        found=[n for n in names if pathlib.PurePosixPath(n).name==id+"-master.apk"]
        assert len(found)==1,names
        pathlib.Path(sys.argv[2],"DexAdvancedLab-"+id+".apk").write_bytes(z.read(found[0]))
PY
  signer=""
  for split in base testmodule conflictmodule freemodule; do
    apk="$folder/DexAdvancedLab-$split.apk"
    "$tools/aapt2" dump badging "$apk" > "$work/badging"
    grep -F "package: name='com.dexadvanced.app.lab' versionCode='$code'" "$work/badging"
    if [[ "$split" == base ]]; then
      grep -F 'launchable-activity:' "$work/badging"
    else
      grep -F "split='$split'" "$work/badging"
      if grep -F 'launchable-activity:' "$work/badging"; then exit 1; fi
    fi
    "$tools/apksigner" verify --print-certs "$apk" > "$work/cert"
    actual="$(sed -n 's/^Signer #1 certificate SHA-256 digest: //p' "$work/cert")"
    [[ "$actual" =~ ^[a-f0-9]{64}$ ]]
    if [[ -z "$signer" ]]; then signer="$actual"; else [[ "$signer" == "$actual" ]]; fi
  done
  if [[ "$mode" == persistent ]]; then [[ "$signer" == "$LAB_SIGNER_SHA256" ]]; fi
  if [[ -n "$previous_signer" ]]; then [[ "$previous_signer" == "$signer" ]]; fi
  previous_signer="$signer"
  python3 - "$folder" "$code" "$version" "$id" "$signer" <<'PY'
import hashlib,json,pathlib,sys
folder=pathlib.Path(sys.argv[1])
code,version,build,signer=int(sys.argv[2]),*sys.argv[3:]
modules=[]
for id,res in [("testmodule","mock.display"),("conflictmodule","mock.display"),("freemodule","mock.camera")]:
    apk=folder/("DexAdvancedLab-"+id+".apk")
    modules.append(dict(id=id,filename=apk.name,version=version,minSdk=31,resources=[res],size=apk.stat().st_size,sha256=hashlib.sha256(apk.read_bytes()).hexdigest()))
catalog=dict(schemaVersion=2,hostId="com.dexadvanced.app.lab",sdkApiVersion=1,buildId=build,hostVersionCode=code,hostSigningSha256=signer,modules=modules)
(folder/"catalog.json").write_text(json.dumps(catalog,indent=2)+"\n")
PY
done
mkdir -p dist/negative
keytool -genkeypair -keystore "$work/wrong.p12" -storetype PKCS12 -alias wrong -storepass android -keypass android -keyalg RSA -keysize 2048 -validity 3650 -dname 'CN=Invalid Lab signer negative test'
"$tools/apksigner" sign --ks "$work/wrong.p12" --ks-key-alias wrong --ks-pass pass:android --key-pass pass:android --out dist/negative/DexAdvancedLab-testmodule-wrong-signer.apk dist/0.4.0-alpha/DexAdvancedLab-testmodule.apk
"$tools/apksigner" verify --print-certs dist/negative/DexAdvancedLab-testmodule-wrong-signer.apk > "$work/wrong-cert"
wrong="$(sed -n 's/^Signer #1 certificate SHA-256 digest: //p' "$work/wrong-cert")"
[[ "$wrong" =~ ^[a-f0-9]{64}$ && "$wrong" != "$previous_signer" ]]
"$tools/aapt2" dump badging dist/negative/DexAdvancedLab-testmodule-wrong-signer.apk > "$work/wrong-badging"
grep -F "package: name='com.dexadvanced.app.lab' versionCode='4'" "$work/wrong-badging"
grep -F "split='testmodule'" "$work/wrong-badging"
cp docs/TEST-PHASE4A.md dist/
printf 'Signing mode: %s\nSigner SHA-256: %s\nCommit: %s\n' "$mode" "$previous_signer" "$GITHUB_SHA" > dist/BUILD-INFO.txt
(cd dist && find . -name '*.apk' -print0 | sort -z | xargs -0 sha256sum > SHA256SUMS.txt)
echo "Both builds verified with identical signing certificate: $previous_signer ($mode)"
