"""Generate and publish the Lab's backward-readable APK catalog."""
import argparse
import datetime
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
BASE_NOTES_ASSET = "assets/dexadvanced/base-release-notes.json"
MAX_NOTES_BYTES = 12_000
MAX_METADATA_BYTES = 65_536
NOTES_SECTIONS = ("features", "fixes", "improvements")
LOCALE_TAG = re.compile(
    r"[A-Za-z]{2,8}(?:-[A-Za-z]{4})?(?:-[A-Za-z]{2}|-[0-9]{3})?"
    r"(?:-[A-Za-z0-9]{5,8}|-[0-9][A-Za-z0-9]{3})*"
)
NOTES_CONTROL = re.compile(r"[\x00-\x1f\x7f-\x9f\u2028\u2029\ud800-\udfff]")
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


def load_metadata(path):
    with path.open("rb") as file:
        payload = file.read(MAX_METADATA_BYTES + 1)
    if len(payload) > MAX_METADATA_BYTES:
        raise ValueError(f"{path.name} exceeds {MAX_METADATA_BYTES} UTF-8 bytes")
    return json.loads(payload.decode("utf-8"))


def encode_metadata(data):
    payload = (json.dumps(data, indent=2, ensure_ascii=False) + "\n").encode("utf-8")
    if len(payload) > MAX_METADATA_BYTES:
        raise ValueError(f"Catalog or index exceeds {MAX_METADATA_BYTES} UTF-8 bytes")
    return payload


def write_json(path, data):
    path.write_bytes(encode_metadata(data))


def validated_release_notes(notes, expected_version, label):
    field = f"{label} releaseNotes"
    if not isinstance(notes, dict) or notes.keys() != {"version", "releaseDate", "translations"}:
        raise ValueError(f"{field}: expected version, releaseDate and translations")
    if not isinstance(notes["version"], str) or notes["version"] != expected_version:
        raise ValueError(f"{field}: version must match {expected_version}")
    date = notes["releaseDate"]
    if not isinstance(date, str) or not re.fullmatch(r"[0-9]{4}-[0-9]{2}-[0-9]{2}", date):
        raise ValueError(f"{field}: releaseDate must be YYYY-MM-DD")
    try:
        datetime.date.fromisoformat(date)
    except ValueError as exc:
        raise ValueError(f"{field}: invalid releaseDate") from exc

    translations = notes["translations"]
    if not isinstance(translations, dict) or "en" not in translations or len(translations) > 8:
        raise ValueError(f"{field}: expected English and at most eight translations")
    locale_tags = set()
    for tag, sections in translations.items():
        if len(tag) > 35 or not LOCALE_TAG.fullmatch(tag) or tag.lower() in locale_tags:
            raise ValueError(f"{field}: invalid or duplicate locale tag")
        locale_tags.add(tag.lower())
        if not isinstance(sections, dict) or sections.keys() - NOTES_SECTIONS or not any(sections.values()):
            raise ValueError(f"{field}: {tag} must have at least one release note")
        for kind, bullets in sections.items():
            if not isinstance(bullets, list) or len(bullets) > 16 or any(
                    not isinstance(text, str) or len(text) > 512 or not text.strip()
                    or NOTES_CONTROL.search(text) for text in bullets):
                raise ValueError(f"{field}: invalid {tag} {kind} bullets")
    # Android's JSONObject may escape forward slashes when it measures the encoded object.
    encoded = json.dumps(notes, separators=(",", ":"), ensure_ascii=False).replace("/", r"\/").encode("utf-8")
    if len(encoded) > MAX_NOTES_BYTES:
        raise ValueError(f"{field}: notes exceed {MAX_NOTES_BYTES} UTF-8 bytes")
    return {"releaseNotes": notes}


def optional_release_notes(entry, expected_version, label):
    if "releaseNotes" not in entry:
        return {}
    return validated_release_notes(entry["releaseNotes"], expected_version, label)


def bundled_release_notes(apk, expected_version):
    with zipfile.ZipFile(apk) as archive:
        entries = [entry for entry in archive.infolist() if entry.filename == BASE_NOTES_ASSET]
        if not entries:
            return {}
        if len(entries) != 1 or entries[0].file_size > 2 * MAX_NOTES_BYTES:
            raise ValueError("Base releaseNotes: duplicate or oversized bundled asset")
        try:
            notes = json.loads(archive.read(entries[0]).decode("utf-8"))
        except ValueError as exc:
            raise ValueError("Base releaseNotes: malformed bundled asset") from exc
    return validated_release_notes(notes, expected_version, "Base")


def verify_catalog_release_notes(folder, catalog):
    for module in catalog["modules"]:
        optional_release_notes(module, module["version"], module["id"])
    notes = optional_release_notes(catalog, catalog["hostVersionName"], "Base")
    if notes and notes != bundled_release_notes(folder / "DexAdvanced-base.apk", catalog["hostVersionName"]):
        raise ValueError("Base releaseNotes do not match the bundled asset")
    return notes


def render_release_notes(catalog_path, output):
    catalog = load_metadata(catalog_path)
    notes = verify_catalog_release_notes(catalog_path.parent, catalog).get("releaseNotes")
    lines = []
    if notes:
        translations = notes["translations"]
        titles = {"vi": "Tiếng Việt", "en": "English"}
        headings = {"vi": ("Tính năng", "Sửa lỗi", "Cải tiến"), "en": ("Features", "Fixes", "Improvements")}
        tags = [tag for tag in ("vi", "en") if tag in translations] + sorted(translations.keys() - titles.keys())
        for tag in tags:
            label = "Ngày phát hành" if tag == "vi" else "Release date"
            lines.extend([f"## {titles.get(tag, tag)}", "", f"{label}: {notes['releaseDate']}", ""])
            for section, heading in zip(NOTES_SECTIONS, headings.get(tag, headings["en"])):
                bullets = translations[tag].get(section, [])
                if bullets:
                    lines.extend([f"### {heading}", ""])
                    for bullet in bullets:
                        escaped = re.sub(r"([\\`*_\[\]<>~])", r"\\\1", bullet.strip())
                        lines.append(f"- {escaped}")
                    lines.append("")
    output.write_text("\n".join(lines), encoding="utf-8")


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


def channel_for_release_state(state):
    if state not in RELEASE_STATES:
        raise ValueError(f"Invalid releaseState: {state}")
    return "stable" if state == "stable" else "dev"


def index_filename_for_state(state):
    return "index.json" if channel_for_release_state(state) == "stable" else "dev-index.json"


def check_module_revision(old, new, allow_preview=False):
    for field in CONTRACT_FIELDS:
        a, b = old.get(field), new.get(field)
        if isinstance(a, list) and isinstance(b, list):
            a, b = sorted(a), sorted(b)
        if a != b:
            raise ValueError(f"{new['id']}: incompatible {field}")
    if module_version_key(new) <= module_version_key(old):
        raise ValueError(f"{new['id']}: module version must be newer")
    if old["releaseState"] == "stable" and new["releaseState"] != "stable" and not allow_preview:
        raise ValueError(f"{new['id']}: a Stable module cannot be replaced by a preview")


def read_embedded_module_metadata(apk_path, module_id):
    if not zipfile.is_zipfile(apk_path):
        return None
    metadata_path = f"assets/dexadvanced/modules/{module_id}.json"
    with zipfile.ZipFile(apk_path) as archive:
        if metadata_path not in archive.namelist():
            return None
        return json.loads(archive.read(metadata_path).decode("utf-8"))


def approved_preview_apk(apk_path, module_id, module):
    state = module.get("releaseState")
    if state not in RELEASE_STATES or state == "stable":
        return False
    embedded = read_embedded_module_metadata(apk_path, module_id)
    if embedded is None:
        return False
    return (
        (embedded.get("id") or embedded.get("moduleId")) == module_id
        and embedded.get("version") == module.get("version")
        and embedded.get("releaseState") == state
        and embedded.get("distributionApproved") is True
    )


def apk_payload(apk):
    with zipfile.ZipFile(apk) as archive:
        return {name: hashlib.sha256(archive.read(name)).hexdigest()
                for name in archive.namelist()
                # AGP records the source commit even when the Base APK's runtime payload is unchanged.
                if not name.endswith("/") and name != "META-INF/version-control-info.textproto" and not re.fullmatch(
                    r"META-INF/(MANIFEST\.MF|[^/]+\.(SF|RSA|DSA|EC))", name, re.IGNORECASE)}


def verify_base_payload(original, rebuilt, ignore=()):
    before, after = apk_payload(original), apk_payload(rebuilt)
    ignored = set(ignore)
    changed = sorted(
        name for name in before.keys() | after.keys()
        if name not in ignored and before.get(name) != after.get(name)
    )
    if changed:
        raise ValueError(f"Rebuilt Base differs from target: {', '.join(changed[:10])}")


def verify_base_permissions(original, rebuilt, aapt2):
    def perms(apk):
        out = subprocess.check_output([aapt2, "dump", "permissions", str(apk)], text=True, encoding="utf-8")
        return sorted(line.strip() for line in out.splitlines() if line.strip().startswith("uses-permission"))
    if perms(original) != perms(rebuilt):
        raise ValueError("Rebuilt Base permissions differ from target")


def verify_apk(folder, metadata, filename):
    if any(metadata.get(key) != value for key, value in apk_metadata(folder, filename).items()):
        raise ValueError(f"{filename} does not match catalog")


def module_index(base, modules):
    return {key: base[key] for key in ("schemaVersion", "hostId", "sdkApiVersion", "buildId", "hostVersionCode",
            "hostVersionName", "hostSigningSha256", "signingMode", "core", "base")} | {
        "moduleUpdateProtocol": 1, "modules": modules}


def valid_base_target(base, build, signer):
    if (not BUILD_ID.fullmatch(build)
            or base.get("buildId") != build or base.get("hostId") != HOST
            or base.get("schemaVersion") != 3 or base.get("signingMode") != "persistent"
            or not re.fullmatch(r"[a-f0-9]{64}", signer) or base.get("hostSigningSha256") != signer):
        raise ValueError("Invalid module OTA target Base or signer")


def target_module(base, build, module_id, signer):
    valid_base_target(base, build, signer)
    if not SPLIT_ID.fullmatch(module_id):
        raise ValueError("Invalid module ID")
    return next(module for module in base["modules"] if module["id"] == module_id)


def resource_dump(apk, aapt2):
    dump = subprocess.check_output([aapt2, "dump", "resources", str(apk)], text=True, encoding="utf-8")
    packages = tuple(re.findall(r"^Package name=(\S+) id=(\S+)", dump, re.MULTILINE))
    ids = dict((name, code) for code, name in re.findall(
        r"^\s*resource (0x[0-9a-fA-F]{8}) (\S+)", dump, re.MULTILINE))
    return packages, ids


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
    packages, ids = resource_dump(original, aapt2)
    new_packages, new_ids = resource_dump(candidate, aapt2)
    if packages != new_packages or any(new_ids.get(name) != code for name, code in ids.items()):
        raise ValueError(f"{module_id}: incompatible Android resource IDs")


def verify_add_module_payload(candidate, target, existing_modules, module_id, module_entry_data, aapt2):
    path = f"assets/dexadvanced/modules/{module_id}.json"
    source = load_json(ROOT / module_id / "module.json")
    with zipfile.ZipFile(candidate) as new:
        if path not in new.namelist():
            raise ValueError(f"{module_id}: missing embedded module contract")
        if json.loads(new.read(path)) != source:
            raise ValueError(f"{module_id}: embedded module contract differs from source")
    new_packages, _ = resource_dump(candidate, aapt2)
    used_ids = set()
    base_pkgs, _ = resource_dump(target / "DexAdvanced-base.apk", aapt2)
    used_ids.update(pkg_id for _, pkg_id in base_pkgs)
    for mod in existing_modules:
        mod_apk = target / f"DexAdvanced-{mod['id']}.apk"
        if mod_apk.exists():
            pkgs, _ = resource_dump(mod_apk, aapt2)
            used_ids.update(pkg_id for _, pkg_id in pkgs)
    collisions = [f"{name}={pkg_id}" for name, pkg_id in new_packages if pkg_id in used_ids]
    if collisions:
        raise ValueError(f"{module_id}: resource package ID collision with Base/splits ({', '.join(collisions)})")
    known_ids = {mod["id"] for mod in existing_modules}
    missing_deps = [dep for dep in module_entry_data.get("dependencies", []) if dep not in known_ids]
    if missing_deps:
        raise ValueError(f"{module_id}: unresolved module dependencies: {', '.join(missing_deps)}")


def generate_module(folder, rebuilt_base, target, build, module_id, signer, aapt2, allow_add=False):
    base = load_metadata(target / "catalog.json")
    valid_base_target(base, build, signer)
    if not SPLIT_ID.fullmatch(module_id):
        raise ValueError(f"Invalid split ID: {module_id}")
    host = version()
    if int(host["hostVersionCode"]) != base["hostVersionCode"] or host["hostVersionName"] != base["hostVersionName"]:
        raise ValueError("Source and target Base use different Android versions")
    filename = f"DexAdvanced-{module_id}.apk"
    verify_apk(target, base["base"], "DexAdvanced-base.apk")
    if allow_add:
        verify_base_payload(target / "DexAdvanced-base.apk", rebuilt_base,
                            ignore=("AndroidManifest.xml", "res/xml/splits0.xml"))
        verify_base_permissions(target / "DexAdvanced-base.apk", rebuilt_base, aapt2)
    else:
        verify_base_payload(target / "DexAdvanced-base.apk", rebuilt_base)
    old = next((m for m in base["modules"] if m["id"] == module_id), None)
    module = module_entry(folder, module_id, base["core"])
    if allow_add:
        if old is not None:
            raise ValueError(f"{module_id}: already exists in target Base (use UPDATE_MODULE)")
        for mod in base["modules"]:
            mod_file = f"DexAdvanced-{mod['id']}.apk"
            if (target / mod_file).exists():
                verify_apk(target, mod, mod_file)
                if (folder / mod_file).exists():
                    verify_base_payload(target / mod_file, folder / mod_file)
        verify_add_module_payload(folder / filename, target, base["modules"], module_id, module, aapt2)
    else:
        if old is None:
            raise ValueError(f"{module_id}: missing from target Base (use ADD_MODULE)")
        verify_apk(target, old, filename)
        verify_module_payload(target / filename, folder / filename, old, aapt2)
        check_module_revision(old, module, allow_preview=module["releaseState"] != "stable")
    write_json(folder / "index.json", module_index(base, [module]))


def publish_module(source, target, build, module_id, signer):
    base = load_metadata(target / "catalog" / build / "catalog.json")
    valid_base_target(base, build, signer)
    if not SPLIT_ID.fullmatch(module_id):
        raise ValueError(f"Invalid split ID: {module_id}")
    old = next((m for m in base["modules"] if m["id"] == module_id), None)
    index = load_metadata(source / "index.json")
    modules = index["modules"]
    if len(modules) != 1 or modules[0]["id"] != module_id or index != module_index(base, modules):
        raise ValueError("Invalid module OTA index")
    module = modules[0]
    optional_release_notes(module, module["version"], module_id)
    filename = f"DexAdvanced-{module_id}.apk"
    apk_path = source / filename
    verify_apk(source, module, filename)
    channel = channel_for_release_state(module["releaseState"])
    is_dev_channel = channel == "dev"
    if is_dev_channel:
        if not approved_preview_apk(apk_path, module_id, module):
            raise ValueError(f"{module_id}: non-stable module APK is missing distributionApproved or metadata mismatch")
    else:
        embedded = read_embedded_module_metadata(apk_path, module_id)
        if embedded is not None and (
            (embedded.get("id") or embedded.get("moduleId")) != module_id
            or embedded.get("version") != module.get("version")
            or embedded.get("releaseState") != "stable"
        ):
            raise ValueError(f"{module_id}: stable module APK metadata does not match index")
    if old is not None:
        check_module_revision(old, module, allow_preview=is_dev_channel)
    dest = target / "module-updates" / build
    pointer = dest / index_filename_for_state(module["releaseState"])
    other_pointer = dest / ("dev-index.json" if not is_dev_channel else "index.json")
    entries = {}
    if pointer.exists():
        previous = load_metadata(pointer)
        if previous != module_index(base, previous["modules"]):
            raise ValueError(f"Existing module OTA {pointer.name} has a different Base")
        entries = {entry["id"]: entry for entry in previous["modules"]}
    last = entries.get(module_id)
    if last is not None and last != module:
        check_module_revision(last, module, allow_preview=is_dev_channel)
    known_ids = {m["id"] for m in base["modules"]} | set(entries)
    if is_dev_channel and other_pointer.exists():
        stable_index = load_metadata(other_pointer)
        if stable_index == module_index(base, stable_index["modules"]):
            known_ids |= {entry["id"] for entry in stable_index["modules"]}
    missing_deps = [dep for dep in module.get("dependencies", []) if dep not in known_ids]
    if missing_deps:
        raise ValueError(f"{module_id}: unresolved module dependencies: {', '.join(missing_deps)}")
    entries[module_id] = module
    payload = encode_metadata(module_index(base, [entries[key] for key in sorted(entries)]))
    apk_dir = dest / module["sha256"]
    if (apk_dir / filename).exists():
        verify_apk(apk_dir, module, filename)
    else:
        apk_dir.mkdir(parents=True, exist_ok=True)
        shutil.copyfile(apk_path, apk_dir / filename)
    pointer.write_bytes(payload)
    print(f"Published {module_id} {module['version']} ({module['releaseState']}) -> {pointer.name}")
    return pointer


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
    extra = {}
    for key in ("category", "entryClass", "activityClass", "iconName"):
        val = module.get(key)
        if isinstance(val, str) and val.strip():
            extra[key] = val.strip()
    for key in ("titleTranslations", "descriptionTranslations"):
        val = module.get(key)
        if isinstance(val, dict) and val:
            extra[key] = val
    deps = module.get("dependencies")
    if isinstance(deps, list) and deps:
        if any(not isinstance(dep, str) or not SPLIT_ID.fullmatch(dep) for dep in deps):
            raise ValueError(f"{module_id}: invalid dependency list")
        extra["dependencies"] = deps
    if "principal" in module:
        extra["principal"] = bool(module["principal"])
    return dict(
        id=module_id, title=module["title"], description=module["description"],
        version=module["version"], releaseState=state, minSdk=module["minSdk"], minCoreApiVersion=minimum,
        requiredCapabilities=required, resources=module.get("resources", module.get("resourceRequests", [])),
        permissions=module["permissions"], capabilities=module.get("capabilities", []),
        **extra,
        **apk_metadata(folder, f"DexAdvanced-{module_id}.apk"),
        **optional_release_notes(module, module["version"], module_id))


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
        base=apk_metadata(folder, "DexAdvanced-base.apk"), modules=modules,
        **bundled_release_notes(folder / "DexAdvanced-base.apk", host["hostVersionName"])))


def publish(source, target, expected_build, pinned_signer="", channel="public"):
    catalog_file = source / "catalog.json"
    catalog = load_metadata(catalog_file)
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
    notes = verify_catalog_release_notes(source, catalog)

    public_pointer = target / "latest.json"
    pointer = target / "acceptance.json" if channel == "acceptance" else public_pointer
    baselines = (public_pointer, pointer) if channel == "acceptance" else (pointer,)
    advances = mode == "persistent" and channel != "catalog-only"
    for baseline in baselines:
        if not advances or not baseline.exists():
            continue
        previous = load_metadata(baseline)
        previous_persistent = previous.get("signingMode") == "persistent"
        older = previous["hostVersionCode"] > catalog["hostVersionCode"]
        same_code = channel != "acceptance" and previous["hostVersionCode"] == catalog["hostVersionCode"]
        crosses_signer = previous.get("hostSigningSha256") != catalog["hostSigningSha256"]
        advances = not (older or previous_persistent and (same_code or crosses_signer))
        if advances and previous_persistent:
            # The previously shipped Host, including RC4, may not enforce this yet.
            prior_id = previous["buildId"]
            if not re.fullmatch(r"[a-f0-9]{40}-[0-9]{1,20}-[0-9]{1,10}", prior_id):
                raise ValueError("Invalid build ID in the previous persistent pointer")
            prior = load_metadata(target / "catalog" / prior_id / "catalog.json")
            if any(prior[key] != previous[key] for key in ("buildId", "hostVersionCode", "hostSigningSha256", "signingMode")):
                raise ValueError("Previous persistent catalog does not match its pointer")
            for module in prior["modules"]:
                module_id = module["id"]
                if module_id not in candidate_versions:
                    raise ValueError(f"{module_id}: missing from the next persistent build")
                if candidate_versions[module_id] < module_version_key(module):
                    raise ValueError(f"{module_id}: logical module version downgrade")
            overlay = target / "module-updates" / prior_id / "index.json"
            same_acceptance_code = (
                baseline == pointer and channel == "acceptance"
                and previous["hostVersionCode"] == catalog["hostVersionCode"]
            )
            if overlay.exists() and not same_acceptance_code:
                updates = load_metadata(overlay)
                if updates != module_index(prior, updates["modules"]):
                    raise ValueError("Invalid module OTA index for previous Base")
                prior_ids = {m["id"] for m in prior["modules"]}
                for module in updates["modules"]:
                    if module["id"] not in prior_ids and (channel == "acceptance" or module.get("releaseState") != "stable"):
                        continue
                    if candidate_versions.get(module["id"], ()) < module_version_key(module):
                        raise ValueError(f"{module['id']}: logical module version downgrade (module OTA)")

    # Trial artifacts stay installable from their own catalog without advertising
    # an upgrade that no installed build on the fixed channel can accept.
    pointer_payload = None
    if advances:
        pointer_fields = ("buildId", "hostVersionCode", "hostVersionName", "hostSigningSha256",
                          "signingMode", "core", "base")
        pointer_payload = encode_metadata({key: catalog[key] for key in pointer_fields} | notes)
    dest = target / "catalog" / expected_build
    if dest.exists():
        if load_metadata(dest / "catalog.json") != catalog or any(
                any(entry.get(key) != value for key, value in apk_metadata(dest, filename).items())
                for entry, filename in files):
            raise ValueError("Published build already exists with different contents")
    else:
        dest.mkdir(parents=True, exist_ok=False)
        for _, filename in files:
            shutil.copyfile(source / filename, dest / filename)
        shutil.copyfile(catalog_file, dest / "catalog.json")
    if pointer_payload is not None:
        pointer.write_bytes(pointer_payload)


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
    render_parser = commands.add_parser("render-release-notes")
    render_parser.add_argument("catalog", type=pathlib.Path)
    render_parser.add_argument("output", type=pathlib.Path)
    module_generate = commands.add_parser("generate-module")
    module_generate.add_argument("folder", type=pathlib.Path)
    module_generate.add_argument("rebuilt_base", type=pathlib.Path)
    module_generate.add_argument("target", type=pathlib.Path)
    module_generate.add_argument("build")
    module_generate.add_argument("module_id")
    module_generate.add_argument("signer")
    module_generate.add_argument("aapt2")
    module_generate.add_argument("--add", action="store_true")
    module_publish = commands.add_parser("publish-module")
    module_publish.add_argument("source", type=pathlib.Path)
    module_publish.add_argument("target", type=pathlib.Path)
    module_publish.add_argument("build")
    module_publish.add_argument("module_id")
    args = parser.parse_args()
    signer = os.environ.get("LAB_SIGNER_SHA256", "")
    if args.command == "generate":
        generate(args.folder, args.build, args.signer, args.signing_mode)
    elif args.command == "render-release-notes":
        render_release_notes(args.catalog, args.output)
    elif args.command == "generate-module":
        generate_module(args.folder, args.rebuilt_base, args.target, args.build, args.module_id, args.signer, args.aapt2, args.add)
    elif args.command == "publish-module":
        if not BUILD_ID.fullmatch(args.build) or not SPLIT_ID.fullmatch(args.module_id):
            parser.error("Invalid Base build ID or split ID")
        publish_module(args.source, args.target, args.build, args.module_id, signer)
    else:
        publish(args.source, args.target, args.build, signer, args.channel)


if __name__ == "__main__":
    main()
