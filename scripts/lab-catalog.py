"""Generate and publish the Lab's backward-readable APK catalog."""
import argparse
import hashlib
import json
import os
import pathlib
import re
import shutil

ROOT = pathlib.Path(__file__).resolve().parents[1]
HOST = "com.dexadvanced.app"
MAX_APK = 64 * 1024 * 1024
RELEASE_STATES = {"stable", "dev", "alpha", "beta", "rc"}
VERSION = re.compile(r"([0-9]+)\.([0-9]+)\.([0-9]+)(?:-(dev|alpha|beta|rc)(?:\.?([0-9]+))?)?(?:\+[0-9A-Za-z.-]+)?")
STAGE_RANK = {"dev": 0, "alpha": 1, "beta": 2, "rc": 3, None: 4}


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
    modules = []
    for module_id in module_ids(folder):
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
                not 1 <= revision <= capabilities.get(key, {}).get("version", 0)
                for key, revision in required.items()):
            raise ValueError(f"{module_id}: requirements exceed this Base")
        modules.append(dict(
            id=module_id, title=module["title"], description=module["description"],
            version=module["version"], releaseState=state, minSdk=module["minSdk"], minCoreApiVersion=minimum,
            requiredCapabilities=required, resources=module.get("resources", module.get("resourceRequests", [])),
            permissions=module["permissions"], capabilities=module.get("capabilities", []),
            **apk_metadata(folder, f"DexAdvanced-{module_id}.apk")))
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
    args = parser.parse_args()
    if args.command == "generate":
        generate(args.folder, args.build, args.signer, args.signing_mode)
    else:
        publish(args.source, args.target, args.build, os.environ.get("LAB_SIGNER_SHA256", ""), args.channel)


if __name__ == "__main__":
    main()
