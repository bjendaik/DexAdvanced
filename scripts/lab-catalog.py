"""Generate and publish the Lab's backward-readable APK catalog."""
import argparse
import hashlib
import json
import os
import pathlib
import re
import shutil
import subprocess
import zipfile

ROOT = pathlib.Path(__file__).resolve().parents[1]
HOST = "com.dexadvanced.app"
MAX_APK = 64 * 1024 * 1024
RELEASE_STATES = {"stable", "dev", "alpha", "beta", "rc"}
VERSION = re.compile(r"([0-9]+)\.([0-9]+)\.([0-9]+)(?:-(dev|alpha|beta|rc)(?:\.?([0-9]+))?)?(?:\+[0-9A-Za-z.-]+)?")
STAGE_RANK = {"dev": 0, "alpha": 1, "beta": 2, "rc": 3, None: 4}
BUILD_ID = re.compile(r"[a-f0-9]{40}-[0-9]{1,20}-[0-9]{1,10}(-upgrade)?")
SPLIT_ID = re.compile(r"(?!base$)[a-z][a-z0-9_]{0,39}")
CONTRACT_FIELDS = ("id", "minSdk", "minCoreApiVersion", "requiredCapabilities",
                   "resources", "permissions", "capabilities")


def properties(path):
    return dict(line.split("=", 1) for line in path.read_text(encoding="ascii").splitlines()
                if line.strip() and not line.startswith("#"))


def load_json(path):
    return json.loads(path.read_text(encoding="utf-8"))


def write_json(path, data):
    path.write_text(json.dumps(data, indent=2, ensure_ascii=False) + "\n", encoding="utf-8")


def apk_metadata(folder, filename):
    file = folder / filename
    size = file.stat().st_size
    if not 0 < size <= MAX_APK:
        raise ValueError(f"Invalid APK size: {filename}")
    return dict(filename=filename, size=size, sha256=hashlib.sha256(file.read_bytes()).hexdigest())


def version():
    return properties(ROOT / "lab-version.properties")


def module_ids(folder):
    ids = version()["moduleIds"].split(",")
    if (folder / "DexAdvanced-spen.apk").is_file():
        ids.append("spen")
    return ids


def module_version_key(module):
    version = module["version"]
    parsed = VERSION.fullmatch(version) if len(version) <= 96 else None
    if not parsed:
        raise ValueError(f"{module['id']}: invalid logical module version")
    major, minor, patch, stage, number = parsed.groups()
    return int(major), int(minor), int(patch), STAGE_RANK[stage], int(number or 0)


def check_module_revision(old, new):
    for field in CONTRACT_FIELDS:
        a, b = old.get(field), new.get(field)
        if isinstance(a, list) and isinstance(b, list):
            a, b = sorted(a), sorted(b)
        if a != b:
            raise ValueError(f"{new['id']}: incompatible {field}")
    if module_version_key(new) <= module_version_key(old):
        raise ValueError(f"{new['id']}: module version must be newer")
    if old["releaseState"] == "stable" and new["releaseState"] != "stable":
        raise ValueError(f"{new['id']}: a Stable module cannot be replaced by a preview")


def apk_payload(apk):
    with zipfile.ZipFile(apk) as archive:
        return {name: hashlib.sha256(archive.read(name)).hexdigest()
                for name in archive.namelist()
                # AGP records the source commit even when the Base APK's runtime payload is unchanged.
                if not name.endswith("/") and name != "META-INF/version-control-info.textproto" and not re.fullmatch(
                    r"META-INF/(MANIFEST\.MF|[^/]+\.(SF|RSA|DSA|EC))", name, re.IGNORECASE)}


def verify_base_payload(original, rebuilt):
    before, after = apk_payload(original), apk_payload(rebuilt)
    changed = sorted(name for name in before.keys() | after.keys() if before.get(name) != after.get(name))
    if changed:
        raise ValueError(f"Rebuilt Base differs from target: {', '.join(changed[:10])}")


def verify_apk(folder, metadata, filename):
    if any(metadata.get(key) != value for key, value in apk_metadata(folder, filename).items()):
        raise ValueError(f"{filename} does not match catalog")


def module_index(base, modules):
    return {key: base[key] for key in ("schemaVersion", "hostId", "sdkApiVersion", "buildId", "hostVersionCode",
            "hostVersionName", "hostSigningSha256", "signingMode", "core", "base")} | {
        "moduleUpdateProtocol": 1, "modules": modules}


def target_module(base, build, module_id, signer):
    if (not BUILD_ID.fullmatch(build) or not SPLIT_ID.fullmatch(module_id)
            or base.get("buildId") != build or base.get("hostId") != HOST
            or base.get("schemaVersion") != 3 or base.get("signingMode") != "persistent"
            or not re.fullmatch(r"[a-f0-9]{64}", signer) or base.get("hostSigningSha256") != signer):
        raise ValueError("Invalid module OTA target Base or signer")
    return next(module for module in base["modules"] if module["id"] == module_id)


def verify_module_payload(original, candidate, module, aapt2):
    module_id = module["id"]
    with zipfile.ZipFile(original) as old, zipfile.ZipFile(candidate) as new:
        if old.read("AndroidManifest.xml") != new.read("AndroidManifest.xml"):
            raise ValueError(f"{module_id}: split manifest differs from target Base")
        path = f"assets/dexadvanced/modules/{module_id}.json"
        source = load_json(ROOT / module_id / "module.json")
        if json.loads(new.read(path)) != source:
            raise ValueError(f"{module_id}: embedded module contract differs from source")
        baseline = json.loads(old.read(path))
        if any(baseline.get(key) != module[key] for key in ("version", "releaseState")):
            raise ValueError(f"{module_id}: target Base does not contain the expected module metadata")
    def resource_ids(apk):
        dump = subprocess.check_output([aapt2, "dump", "resources", str(apk)], text=True, encoding="utf-8")
        packages = tuple(re.findall(r"^Package name=(\S+) id=(\S+)", dump, re.MULTILINE))
        ids = dict((name, code) for code, name in re.findall(
            r"^\s*resource (0x[0-9a-fA-F]{8}) (\S+)", dump, re.MULTILINE))
        return packages, ids
    packages, ids = resource_ids(original)
    new_packages, new_ids = resource_ids(candidate)
    if packages != new_packages or any(new_ids.get(name) != code for name, code in ids.items()):
        raise ValueError(f"{module_id}: incompatible Android resource IDs")


def generate_module(folder, rebuilt_base, target, build, module_id, signer, aapt2):
    base = load_json(target / "catalog.json")
    old = target_module(base, build, module_id, signer)
    host = version()
    if int(host["hostVersionCode"]) != base["hostVersionCode"] or host["hostVersionName"] != base["hostVersionName"]:
        raise ValueError("Source and target Base use different Android versions")
    filename = f"DexAdvanced-{module_id}.apk"
    verify_apk(target, base["base"], "DexAdvanced-base.apk")
    verify_apk(target, old, filename)
    verify_base_payload(target / "DexAdvanced-base.apk", rebuilt_base)
    verify_module_payload(target / filename, folder / filename, old, aapt2)
    module = module_entry(folder, module_id, base["core"])
    check_module_revision(old, module)
    write_json(folder / "index.json", module_index(base, [module]))


def publish_module(source, target, build, module_id, signer):
    base = load_json(target / "catalog" / build / "catalog.json")
    old = target_module(base, build, module_id, signer)
    index = load_json(source / "index.json")
    modules = index["modules"]
    if len(modules) != 1 or modules[0]["id"] != module_id or index != module_index(base, modules):
        raise ValueError("Invalid module OTA index")
    module = modules[0]
    check_module_revision(old, module)
    filename = f"DexAdvanced-{module_id}.apk"
    verify_apk(source, module, filename)
    dest = target / "module-updates" / build
    pointer = dest / "index.json"
    entries = {}
    if pointer.exists():
        previous = load_json(pointer)
        if previous != module_index(base, previous["modules"]):
            raise ValueError("Existing module OTA index has a different Base")
        entries = {entry["id"]: entry for entry in previous["modules"]}
    last = entries.get(module_id)
    if last is not None and last != module:
        check_module_revision(last, module)
    apk_dir = dest / module["sha256"]
    if (apk_dir / filename).exists():
        verify_apk(apk_dir, module, filename)
    else:
        apk_dir.mkdir(parents=True, exist_ok=True)
        shutil.copyfile(source / filename, apk_dir / filename)
    entries[module_id] = module
    write_json(pointer, module_index(base, [entries[key] for key in sorted(entries)]))


def module_entry(folder, module_id, core):
    module = load_json(ROOT / module_id / "module.json")
    if (module.get("id") or module.get("moduleId")) != module_id:
        raise ValueError(f"{module_id}: metadata ID mismatch")
    module_version_key({"id": module_id, "version": module["version"]})
    state = module["releaseState"]
    if state not in RELEASE_STATES or (state != "stable" and module.get("distributionApproved") is not True):
        raise ValueError(f"{module_id}: release state is invalid or experimental distribution was not approved")
    minimum = module["minCoreApiVersion"]
    required = module["requiredCapabilities"]
    if not 1 <= minimum <= core["coreApiVersion"] or any(
            not 1 <= revision <= core["capabilities"].get(key, {}).get("version", 0)
            for key, revision in required.items()):
        raise ValueError(f"{module_id}: requirements exceed this Base")
    return dict(
        id=module_id, title=module["title"], description=module["description"],
        version=module["version"], releaseState=state, minSdk=module["minSdk"], minCoreApiVersion=minimum,
        requiredCapabilities=required, resources=module.get("resources", module.get("resourceRequests", [])),
        permissions=module["permissions"], capabilities=module.get("capabilities", []),
        **apk_metadata(folder, f"DexAdvanced-{module_id}.apk"))


def generate(folder, build, signer, signing_mode):
    if not re.fullmatch(r"[a-f0-9]{64}", signer):
        raise ValueError("A verified Lab signing certificate digest is required")
    host = version()
    contract = properties(ROOT / "core-sdk/src/main/resources/dexadvanced-core.properties")
    capabilities = {}
    for key, definition in contract.items():
        if key.startswith("capability."):
            rev, min_sdk, hardware, access = definition.split(",")
            capabilities[key.removeprefix("capability.")] = dict(
                version=int(rev), minSdk=int(min_sdk), hardware=hardware, access=access)
    core = dict(coreVersion=contract["coreVersion"], coreApiVersion=int(contract["coreApiVersion"]),
                capabilities=capabilities)
    modules = [module_entry(folder, module_id, core) for module_id in module_ids(folder)]
    write_json(folder / "catalog.json", dict(
        schemaVersion=3, hostId=HOST, sdkApiVersion=int(contract["catalogLegacyApi"]),
        buildId=build, hostVersionCode=int(host["hostVersionCode"]), hostVersionName=host["hostVersionName"],
        hostSigningSha256=signer, signingMode=signing_mode, core=core,
        base=apk_metadata(folder, "DexAdvanced-base.apk"), modules=modules))


def publish(source, target, expected_build, pinned_signer="", channel="public"):
    catalog_file = source / "catalog.json"
    catalog = load_json(catalog_file)
    if (not re.fullmatch(r"[a-f0-9]{40}-[0-9]{1,20}-[0-9]{1,10}", expected_build)
            or catalog["buildId"] != expected_build or catalog["hostId"] != HOST):
        raise ValueError("Invalid Lab catalog identity")
    expected_modules = module_ids(source)
    if [module["id"] for module in catalog["modules"]] != expected_modules:
        raise ValueError("Unexpected Lab split set")
    mode = catalog["signingMode"]
    if mode not in {"persistent", "temporary"}:
        raise ValueError("Unexpected CI signing mode")
    if mode == "persistent" and ("spen" not in expected_modules
            or not re.fullmatch(r"[a-f0-9]{64}", pinned_signer)
            or catalog["hostSigningSha256"] != pinned_signer):
        raise ValueError("Persistent publication requires the configured Lab fingerprint and all configured splits")
    candidate_versions = {module["id"]: module_version_key(module) for module in catalog["modules"]}
    files = [(catalog["base"], "DexAdvanced-base.apk")]
    files += [(module, f"DexAdvanced-{module['id']}.apk") for module in catalog["modules"]]
    for entry, filename in files:
        if any(entry.get(key) != value for key, value in apk_metadata(source, filename).items()):
            raise ValueError(f"{filename} does not match catalog")

    public_pointer = target / "latest.json"
    pointer = target / "acceptance.json" if channel == "acceptance" else public_pointer
    baselines = (public_pointer, pointer) if channel == "acceptance" else (pointer,)
    advances = mode == "persistent" and channel != "catalog-only"
    for baseline in baselines:
        if not advances or not baseline.exists():
            continue
        previous = load_json(baseline)
        previous_persistent = previous.get("signingMode") == "persistent"
        older = previous["hostVersionCode"] > catalog["hostVersionCode"]
        same_code = previous["hostVersionCode"] == catalog["hostVersionCode"]
        crosses_signer = previous.get("hostSigningSha256") != catalog["hostSigningSha256"]
        advances = not (older or previous_persistent and (same_code or crosses_signer))
        if advances and previous_persistent:
            # The previously shipped Host, including RC4, may not enforce this yet.
            prior_id = previous["buildId"]
            if not re.fullmatch(r"[a-f0-9]{40}-[0-9]{1,20}-[0-9]{1,10}", prior_id):
                raise ValueError("Invalid build ID in the previous persistent pointer")
            prior = load_json(target / "catalog" / prior_id / "catalog.json")
            if any(prior[key] != previous[key] for key in ("buildId", "hostVersionCode", "hostSigningSha256", "signingMode")):
                raise ValueError("Previous persistent catalog does not match its pointer")
            for module in prior["modules"]:
                module_id = module["id"]
                if module_id not in candidate_versions:
                    raise ValueError(f"{module_id}: missing from the next persistent build")
                if candidate_versions[module_id] < module_version_key(module):
                    raise ValueError(f"{module_id}: logical module version downgrade")
            overlay = target / "module-updates" / prior_id / "index.json"
            if overlay.exists():
                updates = load_json(overlay)
                if updates != module_index(prior, updates["modules"]):
                    raise ValueError("Invalid module OTA index for previous Base")
                for module in updates["modules"]:
                    if candidate_versions.get(module["id"], ()) < module_version_key(module):
                        raise ValueError(f"{module['id']}: logical module version downgrade (module OTA)")

    dest = target / "catalog" / expected_build
    if dest.exists():
        if load_json(dest / "catalog.json") != catalog or any(
                any(entry.get(key) != value for key, value in apk_metadata(dest, filename).items())
                for entry, filename in files):
            raise ValueError("Published build already exists with different contents")
    else:
        dest.mkdir(parents=True, exist_ok=False)
        for _, filename in files:
            shutil.copyfile(source / filename, dest / filename)
        shutil.copyfile(catalog_file, dest / "catalog.json")
    # Trial artifacts stay installable from their own catalog without advertising
    # an upgrade that no installed build on the fixed channel can accept.
    if advances:
        write_json(pointer, {key: catalog[key] for key in (
            "buildId", "hostVersionCode", "hostVersionName", "hostSigningSha256", "signingMode", "core", "base")})


def main():
    parser = argparse.ArgumentParser()
    commands = parser.add_subparsers(dest="command", required=True)
    generate_parser = commands.add_parser("generate")
    generate_parser.add_argument("folder", type=pathlib.Path)
    generate_parser.add_argument("build")
    generate_parser.add_argument("signer")
    generate_parser.add_argument("signing_mode", choices=["temporary", "persistent", "local"])
    publish_parser = commands.add_parser("publish")
    publish_parser.add_argument("source", type=pathlib.Path)
    publish_parser.add_argument("target", type=pathlib.Path)
    publish_parser.add_argument("build")
    publish_parser.add_argument("--channel", choices=["public", "acceptance", "catalog-only"], default="public")
    module_generate = commands.add_parser("generate-module")
    module_generate.add_argument("folder", type=pathlib.Path)
    module_generate.add_argument("rebuilt_base", type=pathlib.Path)
    module_generate.add_argument("target", type=pathlib.Path)
    module_generate.add_argument("build")
    module_generate.add_argument("module_id")
    module_generate.add_argument("signer")
    module_generate.add_argument("aapt2")
    module_publish = commands.add_parser("publish-module")
    module_publish.add_argument("source", type=pathlib.Path)
    module_publish.add_argument("target", type=pathlib.Path)
    module_publish.add_argument("build")
    module_publish.add_argument("module_id")
    args = parser.parse_args()
    signer = os.environ.get("LAB_SIGNER_SHA256", "")
    if args.command == "generate":
        generate(args.folder, args.build, args.signer, args.signing_mode)
    elif args.command == "generate-module":
        generate_module(args.folder, args.rebuilt_base, args.target, args.build, args.module_id, args.signer, args.aapt2)
    elif args.command == "publish-module":
        if not BUILD_ID.fullmatch(args.build) or not SPLIT_ID.fullmatch(args.module_id):
            parser.error("Invalid Base build ID or split ID")
        publish_module(args.source, args.target, args.build, args.module_id, signer)
    else:
        publish(args.source, args.target, args.build, signer, args.channel)


if __name__ == "__main__":
    main()
