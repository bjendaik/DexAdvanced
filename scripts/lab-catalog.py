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
RESOURCE_PACKAGE_IDS_FILE = "resource-package-ids.json"
BASE_RESOURCE_PACKAGE_ID = "0x7f"
DYNAMIC_PACKAGE_ID_MIN = 0x80
DYNAMIC_PACKAGE_ID_MAX = 0xfe
# Narrowly scoped one-time repair for Game Mapper DEV1/DEV2 which collided with Workspace Manager (0x89)
# before cross-channel OTA package ID reservation existed. Never apply to unrelated modules or Stable IDs.
ONE_TIME_DEV_REPAIRS = {
    (
        "1f0bffcdc82e489b4ead9bd797414e4a15d43b24-52452036548-1",
        "gamemapper",
    ): {
        "collidingPackageId": "0x89",
        "ownerModuleId": "workspace",
        "targetPackageId": "0x8a",
        "minVersion": "0.1.0-dev.3",
        "note": "One-time DEV3 repair moving gamemapper from colliding 0x89 (owned by workspace) to 0x8a.",
    }
}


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
        # GitHub Releases use English only; the verified catalog retains all locales.
        english = notes["translations"]["en"]
        lines.extend([f"Release date: {notes['releaseDate']}", ""])
        for section, heading in zip(NOTES_SECTIONS, ("Features", "Fixes", "Improvements")):
            bullets = english.get(section, [])
            if bullets:
                lines.extend([f"## {heading}", ""])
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
    if not (folder / filename).is_file():
        raise ValueError(f"{filename}: APK missing for catalog verification")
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


def normalize_package_id(raw):
    if isinstance(raw, int) and not isinstance(raw, bool):
        value = raw
    elif isinstance(raw, str):
        text = raw.strip().lower()
        if text.startswith("0x"):
            text = text[2:]
        if not re.fullmatch(r"[0-9a-f]{1,2}", text):
            raise ValueError(f"Invalid Android resource package ID: {raw!r}")
        value = int(text, 16)
    else:
        raise ValueError(f"Invalid Android resource package ID: {raw!r}")
    if not 0x02 <= value <= DYNAMIC_PACKAGE_ID_MAX:
        raise ValueError(f"Resource package ID out of valid range: 0x{value:02x}")
    return f"0x{value:02x}"


def resource_dump(apk, aapt2):
    if not aapt2 or not isinstance(aapt2, str):
        raise ValueError("aapt2 executable path is required for resource table verification")
    apk_path = pathlib.Path(apk)
    if not apk_path.is_file():
        raise ValueError(f"{apk_path.name}: APK missing for resource verification")
    try:
        dump = subprocess.check_output([aapt2, "dump", "resources", str(apk_path)], text=True, encoding="utf-8")
    except (OSError, subprocess.SubprocessError) as exc:
        raise ValueError(f"{apk_path.name}: failed to inspect APK resource table with aapt2") from exc
    packages = tuple(re.findall(r"^Package name=(\S+) id=(\S+)", dump, re.MULTILINE))
    ids = dict((name, code) for code, name in re.findall(
        r"^\s*resource (0x[0-9a-fA-F]{8}) (\S+)", dump, re.MULTILINE))
    return packages, ids


def inspect_apk_resource_table(apk, aapt2, expect_base=False):
    packages, ids = resource_dump(apk, aapt2)
    if len(packages) != 1 or not ids:
        raise ValueError(
            f"{pathlib.Path(apk).name}: missing or malformed Android resource table "
            f"(packages={len(packages)}, resource IDs={len(ids)})"
        )
    pkg_name, raw_id = packages[0]
    pkg_id = normalize_package_id(raw_id)
    if expect_base and pkg_id != BASE_RESOURCE_PACKAGE_ID:
        raise ValueError(f"{pathlib.Path(apk).name}: expected Base package ID {BASE_RESOURCE_PACKAGE_ID}, got {pkg_id}")
    expected_prefix = pkg_id.lower()
    for res_name, res_code in ids.items():
        if not res_code.lower().startswith(expected_prefix):
            raise ValueError(
                f"{pathlib.Path(apk).name}: resource {res_name} ({res_code}) does not match package ID {pkg_id}"
            )
    return pkg_name, pkg_id, ids


def is_allowed_one_time_dev_repair(build, module_id, module_data, previous_pkg_id=None, candidate_pkg_id=None):
    repair = ONE_TIME_DEV_REPAIRS.get((build, module_id))
    if not repair or not isinstance(module_data, dict):
        return False
    if module_data.get("releaseState") == "stable":
        return False
    version_text = module_data.get("version")
    if not isinstance(version_text, str):
        return False
    if module_version_key({"id": module_id, "version": version_text}) < module_version_key(
        {"id": module_id, "version": repair["minVersion"]}
    ):
        return False
    if previous_pkg_id is not None and normalize_package_id(previous_pkg_id) != repair["collidingPackageId"]:
        return False
    if candidate_pkg_id is not None and normalize_package_id(candidate_pkg_id) != repair["targetPackageId"]:
        return False
    return True


def load_resource_reservations(path, build):
    if not path.is_file():
        return {"allocations": {}, "retiredPackageIds": {}}
    data = load_metadata(path)
    if (
        not isinstance(data, dict)
        or data.get("schemaVersion") != 1
        or data.get("hostId") != HOST
        or data.get("buildId") != build
        or normalize_package_id(data.get("basePackageId", "")) != BASE_RESOURCE_PACKAGE_ID
    ):
        raise ValueError(f"Malformed resource package ID reservation file: {path.name}")
    raw_allocs = data.get("allocations", {})
    raw_retired = data.get("retiredPackageIds", {})
    if not isinstance(raw_allocs, dict) or not isinstance(raw_retired, dict):
        raise ValueError(f"Malformed allocations or retiredPackageIds in {path.name}")
    allocations = {}
    seen_ids = {BASE_RESOURCE_PACKAGE_ID: "base"}
    for mod_id, entry in raw_allocs.items():
        if not SPLIT_ID.fullmatch(mod_id) or not isinstance(entry, dict):
            raise ValueError(f"Invalid reservation entry for {mod_id!r} in {path.name}")
        pkg_id = normalize_package_id(entry.get("packageId", ""))
        if pkg_id in seen_ids:
            raise ValueError(
                f"Duplicate reserved resource package ID {pkg_id} ({seen_ids[pkg_id]} vs {mod_id}) in {path.name}"
            )
        seen_ids[pkg_id] = mod_id
        rec = {
            "packageId": pkg_id,
            "resourcePackage": str(entry.get("resourcePackage") or f"{HOST}.{mod_id}"),
            "source": str(entry.get("source") or "ota"),
        }
        if isinstance(entry.get("note"), str) and entry["note"].strip():
            rec["note"] = entry["note"].strip()
        allocations[mod_id] = rec
    retired = {}
    for raw_pkg_id, entry in raw_retired.items():
        pkg_id = normalize_package_id(raw_pkg_id)
        if not isinstance(entry, dict):
            raise ValueError(f"Invalid retired package ID entry for {pkg_id} in {path.name}")
        if pkg_id in seen_ids:
            raise ValueError(f"Retired resource package ID {pkg_id} collides with active owner {seen_ids[pkg_id]}")
        seen_ids[pkg_id] = f"retired:{entry.get('moduleId', '')}"
        retired[pkg_id] = dict(entry)
    return {"allocations": allocations, "retiredPackageIds": retired}


def encode_resource_reservations(build, allocations, retired):
    ordered_allocs = {mod_id: allocations[mod_id] for mod_id in sorted(allocations)}
    ordered_retired = {pkg_id: retired[pkg_id] for pkg_id in sorted(retired)}
    return encode_metadata(
        {
            "schemaVersion": 1,
            "hostId": HOST,
            "buildId": build,
            "basePackageId": BASE_RESOURCE_PACKAGE_ID,
            "allocations": ordered_allocs,
            "retiredPackageIds": ordered_retired,
        }
    )


def _locate_ota_apk(ota_dir, entry):
    filename = entry.get("filename") or f"DexAdvanced-{entry['id']}.apk"
    sha = entry.get("sha256", "")
    if sha:
        by_sha = ota_dir / sha / filename
        if by_sha.is_file():
            verify_apk(ota_dir / sha, entry, filename)
            return by_sha
    direct = ota_dir / filename
    if direct.is_file():
        verify_apk(ota_dir, entry, filename)
        return direct
    raise ValueError(f"{entry['id']}: missing OTA APK {filename} ({sha}) for resource collision verification")


def collect_resource_package_registry(base, base_apk_dir, ota_dir, aapt2):
    build = base["buildId"]
    base_apk = base_apk_dir / "DexAdvanced-base.apk"
    # Fail closed: a missing or altered baseline cannot prove an ID is free.
    verify_apk(base_apk_dir, base["base"], base_apk.name)
    _, base_pkg_id, _ = inspect_apk_resource_table(base_apk, aapt2, expect_base=True)

    owners = {base_pkg_id: "base"}
    by_module = {}
    repaired_prior_collisions = {}

    def record_module(mod_id, pkg_id, pkg_name, source_label, allow_known_dev_collision=False):
        if pkg_id == base_pkg_id:
            raise ValueError(f"{mod_id}: resource package ID {pkg_id} collides with Base APK")
        existing_owner = owners.get(pkg_id)
        if existing_owner is not None and existing_owner != mod_id:
            repair = ONE_TIME_DEV_REPAIRS.get((build, mod_id))
            if (
                allow_known_dev_collision
                and repair is not None
                and pkg_id == repair["collidingPackageId"]
                and existing_owner == repair["ownerModuleId"]
            ):
                repaired_prior_collisions[mod_id] = pkg_id
                return
            raise ValueError(
                f"Existing resource package ID collision on {build}: {mod_id} and {existing_owner} both use {pkg_id}"
            )
        prev = by_module.get(mod_id)
        if prev is not None and prev["packageId"] != pkg_id:
            repair = ONE_TIME_DEV_REPAIRS.get((build, mod_id))
            if (
                allow_known_dev_collision
                and repair is not None
                and pkg_id == repair["collidingPackageId"]
                and prev["packageId"] == repair["targetPackageId"]
            ):
                return
            raise ValueError(
                f"{mod_id}: inconsistent resource package IDs across sources ({prev['packageId']} vs {pkg_id})"
            )
        owners[pkg_id] = mod_id
        if prev is None:
            by_module[mod_id] = {
                "packageId": pkg_id,
                "resourcePackage": pkg_name,
                "source": source_label,
            }

    # 1. Base-bundled modules from immutable Base catalog.
    for mod in base["modules"]:
        mod_apk = base_apk_dir / f"DexAdvanced-{mod['id']}.apk"
        verify_apk(base_apk_dir, mod, mod_apk.name)
        pkg_name, pkg_id, _ = inspect_apk_resource_table(mod_apk, aapt2)
        record_module(mod["id"], pkg_id, pkg_name, "base-catalog")

    # 2. Durable reservations (allocations + retired IDs) for this Base Build ID.
    reservations = {"allocations": {}, "retiredPackageIds": {}}
    if ota_dir is not None and ota_dir.is_dir():
        reservations = load_resource_reservations(ota_dir / RESOURCE_PACKAGE_IDS_FILE, build)
        for mod_id, rec in reservations["allocations"].items():
            record_module(mod_id, rec["packageId"], rec["resourcePackage"], rec["source"])
            if "note" in rec:
                by_module[mod_id]["note"] = rec["note"]

    retired = dict(reservations["retiredPackageIds"])
    for pkg_id, meta in retired.items():
        if pkg_id in owners:
            raise ValueError(f"Retired resource package ID {pkg_id} collides with {owners[pkg_id]}")

    # 3. Independently published Stable and DEV OTA indexes and their actual APKs.
    if ota_dir is not None and ota_dir.is_dir():
        for idx_name, is_dev_idx in (("index.json", False), ("dev-index.json", True)):
            idx_path = ota_dir / idx_name
            if not idx_path.is_file():
                continue
            idx_data = load_metadata(idx_path)
            if idx_data != module_index(base, idx_data["modules"]):
                raise ValueError(f"Existing module OTA {idx_name} has a different Base")
            for entry in idx_data["modules"]:
                apk_file = _locate_ota_apk(ota_dir, entry)
                pkg_name, pkg_id, _ = inspect_apk_resource_table(apk_file, aapt2)
                record_module(
                    entry["id"],
                    pkg_id,
                    pkg_name,
                    "ota",
                    allow_known_dev_collision=is_dev_idx,
                )

    return {
        "basePackageId": base_pkg_id,
        "owners": owners,
        "byModule": by_module,
        "retiredPackageIds": retired,
        "repairedPriorCollisions": repaired_prior_collisions,
    }


def resolve_module_package_id(target, build, module_id, aapt2, ota_dir=None):
    base = load_metadata(target / "catalog.json")
    if base.get("buildId") != build or base.get("hostId") != HOST:
        raise ValueError("Invalid target Base catalog for package ID resolution")
    if not SPLIT_ID.fullmatch(module_id):
        raise ValueError(f"Invalid split ID: {module_id}")
    source_meta = load_json(ROOT / module_id / "module.json")
    resolved_ota = ota_dir if ota_dir is not None else (target / "ota")
    registry = collect_resource_package_registry(base, target, resolved_ota, aapt2)

    if module_id in registry["repairedPriorCollisions"]:
        prior_bad = registry["repairedPriorCollisions"][module_id]
        repair = ONE_TIME_DEV_REPAIRS.get((build, module_id))
        if not repair or not is_allowed_one_time_dev_repair(
            build, module_id, source_meta, previous_pkg_id=prior_bad, candidate_pkg_id=repair["targetPackageId"]
        ):
            raise ValueError(
                f"{module_id}: existing colliding DEV package ID {prior_bad} cannot be repaired for version {source_meta.get('version')}"
            )
        target_id = repair["targetPackageId"]
        if target_id in registry["owners"] and registry["owners"][target_id] != module_id:
            raise ValueError(f"{module_id}: repair target package ID {target_id} is already owned by {registry['owners'][target_id]}")
        if target_id in registry["retiredPackageIds"]:
            raise ValueError(f"{module_id}: repair target package ID {target_id} is retired")
        return target_id

    if module_id in registry["byModule"]:
        return registry["byModule"][module_id]["packageId"]

    reserved_ids = set(registry["owners"]) | set(registry["retiredPackageIds"])
    for code in range(DYNAMIC_PACKAGE_ID_MIN, DYNAMIC_PACKAGE_ID_MAX + 1):
        candidate_id = f"0x{code:02x}"
        if candidate_id not in reserved_ids:
            return candidate_id
    raise ValueError(f"{module_id}: no unused dynamic resource package IDs remaining for Base {build}")


def validate_candidate_resource_package_id(candidate_apk, base, base_apk_dir, ota_dir, module_id, module_data, aapt2):
    cand_pkg_name, cand_pkg_id, _ = inspect_apk_resource_table(candidate_apk, aapt2)
    registry = collect_resource_package_registry(base, base_apk_dir, ota_dir, aapt2)
    build = base["buildId"]

    if cand_pkg_id == registry["basePackageId"]:
        raise ValueError(
            f"{module_id}: resource package ID collision with Base ({cand_pkg_name}={cand_pkg_id})"
        )
    if not DYNAMIC_PACKAGE_ID_MIN <= int(cand_pkg_id, 16) <= DYNAMIC_PACKAGE_ID_MAX:
        raise ValueError(f"{module_id}: resource package ID {cand_pkg_id} is outside the dynamic split range")
    retired_owner = registry["retiredPackageIds"].get(cand_pkg_id)
    if retired_owner is not None and retired_owner.get("moduleId") != module_id:
        raise ValueError(
            f"{module_id}: resource package ID {cand_pkg_id} is retired/reserved for {retired_owner.get('moduleId', 'another module')}"
        )
    owner = registry["owners"].get(cand_pkg_id)
    if owner is not None and owner != module_id:
        raise ValueError(
            f"{module_id}: resource package ID collision ({cand_pkg_name}={cand_pkg_id} already owned by {owner})"
        )
    established = registry["byModule"].get(module_id)
    if established is not None:
        if cand_pkg_id != established["packageId"]:
            raise ValueError(
                f"{module_id}: incompatible Android resource package ID change ({established['packageId']} -> {cand_pkg_id})"
            )
    elif module_id in registry["repairedPriorCollisions"]:
        prior_bad = registry["repairedPriorCollisions"][module_id]
        if not is_allowed_one_time_dev_repair(
            build, module_id, module_data, previous_pkg_id=prior_bad, candidate_pkg_id=cand_pkg_id
        ):
            raise ValueError(
                f"{module_id}: unapproved resource package ID transition ({prior_bad} -> {cand_pkg_id})"
            )
    return cand_pkg_name, cand_pkg_id, registry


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
    if not packages or packages != new_packages or any(new_ids.get(name) != code for name, code in ids.items()):
        raise ValueError(f"{module_id}: incompatible Android resource IDs")


def verify_add_module_payload(candidate, target, existing_modules, module_id, module_entry_data, aapt2, base=None, ota_dir=None):
    path = f"assets/dexadvanced/modules/{module_id}.json"
    source = load_json(ROOT / module_id / "module.json")
    with zipfile.ZipFile(candidate) as new:
        if path not in new.namelist():
            raise ValueError(f"{module_id}: missing embedded module contract")
        if json.loads(new.read(path)) != source:
            raise ValueError(f"{module_id}: embedded module contract differs from source")
    resolved_base = base if base is not None else load_metadata(target / "catalog.json")
    resolved_ota = ota_dir if ota_dir is not None else (target / "ota")
    _, _, registry = validate_candidate_resource_package_id(
        candidate, resolved_base, target, resolved_ota, module_id, module_entry_data, aapt2
    )
    known_ids = {mod["id"] for mod in existing_modules} | set(registry["byModule"])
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
    ota_dir = target / "ota"
    if allow_add:
        if old is not None:
            raise ValueError(f"{module_id}: already exists in target Base (use UPDATE_MODULE)")
        for mod in base["modules"]:
            mod_file = f"DexAdvanced-{mod['id']}.apk"
            verify_apk(target, mod, mod_file)
            if (folder / mod_file).exists():
                verify_base_payload(target / mod_file, folder / mod_file)
        verify_add_module_payload(
            folder / filename, target, base["modules"], module_id, module, aapt2, base=base, ota_dir=ota_dir
        )
    else:
        if old is None:
            raise ValueError(f"{module_id}: missing from target Base (use ADD_MODULE)")
        verify_apk(target, old, filename)
        verify_module_payload(target / filename, folder / filename, old, aapt2)
        check_module_revision(old, module, allow_preview=module["releaseState"] != "stable")
        validate_candidate_resource_package_id(folder / filename, base, target, ota_dir, module_id, module, aapt2)
    write_json(folder / "index.json", module_index(base, [module]))


def publish_module(source, target, build, module_id, signer, aapt2=None):
    if not aapt2:
        raise ValueError(f"{module_id}: aapt2 is required to verify APK resource tables before publication")
    base_dir = target / "catalog" / build
    base = load_metadata(base_dir / "catalog.json")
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
    # Re-verify actual APK resource tables and reservations across Base, Stable, and DEV under the catalog lock.
    cand_pkg_name, cand_pkg_id, registry = validate_candidate_resource_package_id(
        apk_path, base, base_dir, dest, module_id, module, aapt2
    )
    known_ids = {m["id"] for m in base["modules"]} | set(entries) | set(registry["byModule"])
    if is_dev_channel and other_pointer.exists():
        stable_index = load_metadata(other_pointer)
        if stable_index == module_index(base, stable_index["modules"]):
            known_ids |= {entry["id"] for entry in stable_index["modules"]}
    missing_deps = [dep for dep in module.get("dependencies", []) if dep not in known_ids]
    if missing_deps:
        raise ValueError(f"{module_id}: unresolved module dependencies: {', '.join(missing_deps)}")
    entries[module_id] = module
    payload = encode_metadata(module_index(base, [entries[key] for key in sorted(entries)]))
    updated_allocs = dict(registry["byModule"])
    alloc_record = {
        "packageId": cand_pkg_id,
        "resourcePackage": cand_pkg_name,
        "source": "base-catalog" if old is not None else "ota",
    }
    repair = ONE_TIME_DEV_REPAIRS.get((build, module_id))
    if repair and module_id in registry["repairedPriorCollisions"] and cand_pkg_id == repair["targetPackageId"]:
        alloc_record["note"] = repair["note"]
    elif module_id in updated_allocs and "note" in updated_allocs[module_id]:
        alloc_record["note"] = updated_allocs[module_id]["note"]
    updated_allocs[module_id] = alloc_record
    reservations_payload = encode_resource_reservations(build, updated_allocs, registry["retiredPackageIds"])
    apk_dir = dest / module["sha256"]
    if (apk_dir / filename).exists():
        verify_apk(apk_dir, module, filename)
    else:
        apk_dir.mkdir(parents=True, exist_ok=True)
        shutil.copyfile(apk_path, apk_dir / filename)
    pointer.write_bytes(payload)
    (dest / RESOURCE_PACKAGE_IDS_FILE).write_bytes(reservations_payload)
    print(f"Published {module_id} {module['version']} ({module['releaseState']}, {cand_pkg_id}) -> {pointer.name}")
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
    module_resolve = commands.add_parser("resolve-package-id")
    module_resolve.add_argument("target", type=pathlib.Path)
    module_resolve.add_argument("build")
    module_resolve.add_argument("module_id")
    module_resolve.add_argument("aapt2")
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
    module_publish.add_argument("--aapt2", required=True)
    args = parser.parse_args()
    signer = os.environ.get("LAB_SIGNER_SHA256", "")
    if args.command == "generate":
        generate(args.folder, args.build, args.signer, args.signing_mode)
    elif args.command == "render-release-notes":
        render_release_notes(args.catalog, args.output)
    elif args.command == "resolve-package-id":
        if not BUILD_ID.fullmatch(args.build) or not SPLIT_ID.fullmatch(args.module_id):
            parser.error("Invalid Base build ID or split ID")
        print(resolve_module_package_id(args.target, args.build, args.module_id, args.aapt2))
    elif args.command == "generate-module":
        generate_module(args.folder, args.rebuilt_base, args.target, args.build, args.module_id, args.signer, args.aapt2, args.add)
    elif args.command == "publish-module":
        if not BUILD_ID.fullmatch(args.build) or not SPLIT_ID.fullmatch(args.module_id):
            parser.error("Invalid Base build ID or split ID")
        publish_module(args.source, args.target, args.build, args.module_id, signer, aapt2=args.aapt2)
    else:
        publish(args.source, args.target, args.build, signer, args.channel)


if __name__ == "__main__":
    main()
