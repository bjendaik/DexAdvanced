import importlib.util
import json
import pathlib
import subprocess
import tempfile
import unittest
import zipfile
from unittest.mock import patch

spec = importlib.util.spec_from_file_location("lab_catalog", pathlib.Path(__file__).with_name("lab-catalog.py"))
catalog = importlib.util.module_from_spec(spec)
spec.loader.exec_module(catalog)

BASE_NOTES = {"version": "0.4.32", "releaseDate": "2026-12-17",
              "translations": {"en": {"features": ["Base notes."]}}}
CAMERA_NOTES = {"version": "0.1.0-dev.3", "releaseDate": "2026-12-17",
                "translations": {"en": {"fixes": ["Camera viewer fix."]},
                                 "vi": {"fixes": ["Sửa lỗi Camera Viewer."]}}}
INDEX_KEYS = {
    "schemaVersion", "hostId", "sdkApiVersion", "buildId", "hostVersionCode", "hostVersionName",
    "hostSigningSha256", "signingMode", "core", "base", "moduleUpdateProtocol", "modules",
}


def write_baseline_apks(folder, base):
    for entry in [{"id": "base"}, *base["modules"]]:
        filename = f"DexAdvanced-{entry['id']}.apk"
        with zipfile.ZipFile(folder / filename, "w") as apk:
            apk.writestr("classes.dex", f"baseline-{entry['id']}")
        metadata = catalog.apk_metadata(folder, filename)
        if entry["id"] == "base":
            base["base"] = metadata
        else:
            entry.update(metadata)


def resource_table(package, package_id):
    return f"Package name={package} id={package_id:02x}\n  resource 0x{package_id:02x}010001 string/title\n"


class ModuleOtaTest(unittest.TestCase):
    def test_display_control_can_update_with_same_base(self):
        old = {"id": "displaycontrol", "version": "1.0.0", "releaseState": "stable", "resources": ["display.external.mode"]}
        new = {**old, "version": "1.0.1"}
        catalog.check_module_revision(old, new)
        with self.assertRaisesRegex(ValueError, "newer"):
            catalog.check_module_revision(new, old)
        with self.assertRaisesRegex(ValueError, "resources"):
            catalog.check_module_revision(old, {**new, "resources": []})

    def test_rebuilt_base_must_have_the_same_payload(self):
        with tempfile.TemporaryDirectory() as directory:
            before = pathlib.Path(directory) / "original.apk"
            after = pathlib.Path(directory) / "rebuilt.apk"
            for path, code in ((before, b"original"), (after, b"original")):
                with zipfile.ZipFile(path, "w") as apk:
                    apk.writestr("classes.dex", code)
                    apk.writestr("META-INF/DEX.SF", path.name)
                    apk.writestr("META-INF/version-control-info.textproto", path.name)
            catalog.verify_base_payload(before, after)
            with zipfile.ZipFile(after, "w") as apk:
                apk.writestr("classes.dex", b"incompatible")
            with self.assertRaisesRegex(ValueError, "classes.dex"):
                catalog.verify_base_payload(before, after)

    def test_camera_and_display_publication_only_mutate_the_module_index(self):
        with tempfile.TemporaryDirectory() as directory:
            root = pathlib.Path(directory)
            build = "a" * 40 + "-12-1"
            signer = "b" * 64
            published = root / "catalog" / build
            published.mkdir(parents=True)
            original_camera = {"id": "camera", "version": "0.1.0-dev.2", "releaseState": "dev"}
            original_display = {"id": "displaycontrol", "version": "1.0.0", "releaseState": "stable"}
            base = dict(schemaVersion=3, hostId="com.dexadvanced.app", sdkApiVersion=1, buildId=build,
                        hostVersionCode=107, hostVersionName="0.4.32", hostSigningSha256=signer,
                        signingMode="persistent", core={"coreApiVersion": 2, "coreVersion": "1.4.1"},
                        base={"sha256": "d" * 64}, modules=[original_camera, original_display], releaseNotes=BASE_NOTES)
            write_baseline_apks(published, base)
            catalog.write_json(published / "catalog.json", base)
            original_catalog = (published / "catalog.json").read_bytes()
            (root / "latest.json").write_bytes(b"original latest pointer")
            (root / "acceptance.json").write_bytes(b"original acceptance pointer")
            artifact = root / "artifact"
            artifact.mkdir()
            def fake_aapt(cmd, **_kwargs):
                apk_name = pathlib.Path(cmd[-1]).name
                if "camera" in apk_name:
                    return "Package name=com.dexadvanced.app.camera id=85\n  resource 0x85010001 string/cam\n"
                if "displaycontrol" in apk_name:
                    return "Package name=com.dexadvanced.app.displaycontrol id=81\n  resource 0x81010001 string/dc\n"
                return resource_table("com.dexadvanced.app", 0x7f)

            with patch.object(catalog.subprocess, "check_output", side_effect=fake_aapt):
                for old, version in ((original_camera, "0.1.0-dev.3"), (original_display, "1.0.1")):
                    module_id = old["id"]
                    apk = f"DexAdvanced-{module_id}.apk"
                    embedded = {**old, "version": version}
                    if old["releaseState"] != "stable":
                        embedded["distributionApproved"] = True
                    with zipfile.ZipFile(artifact / apk, "w") as archive:
                        archive.writestr(f"assets/dexadvanced/modules/{module_id}.json", json.dumps(embedded))
                    candidate = {**old, "version": version, **catalog.apk_metadata(artifact, apk)}
                    if module_id == "camera":
                        candidate["releaseNotes"] = {**CAMERA_NOTES, "version": old["version"]}
                        catalog.write_json(artifact / "index.json", catalog.module_index(base, [candidate]))
                        with self.assertRaisesRegex(ValueError, "releaseNotes"):
                            catalog.publish_module(artifact, root, build, module_id, signer, aapt2="aapt2")
                        self.assertFalse((root / "module-updates").exists())
                        candidate["releaseNotes"] = CAMERA_NOTES
                    catalog.write_json(artifact / "index.json", catalog.module_index(base, [candidate]))
                    catalog.publish_module(artifact, root, build, module_id, signer, aapt2="aapt2")
                    self.assertEqual((artifact / apk).read_bytes(), (root / "module-updates" / build / candidate["sha256"] / apk).read_bytes())
            stable_index = catalog.load_json(root / "module-updates" / build / "index.json")
            dev_index = catalog.load_json(root / "module-updates" / build / "dev-index.json")
            self.assertEqual(INDEX_KEYS, set(stable_index))
            self.assertEqual(INDEX_KEYS, set(dev_index))
            self.assertEqual({"displaycontrol": "1.0.1"},
                              {module["id"]: module["version"] for module in stable_index["modules"]})
            self.assertEqual({"camera": "0.1.0-dev.3"},
                              {module["id"]: module["version"] for module in dev_index["modules"]})
            self.assertEqual(CAMERA_NOTES, dev_index["modules"][0]["releaseNotes"])
            self.assertNotIn("releaseNotes", stable_index["modules"][0])
            self.assertEqual(original_catalog, (published / "catalog.json").read_bytes())
            self.assertEqual(b"original latest pointer", (root / "latest.json").read_bytes())
            self.assertEqual(b"original acceptance pointer", (root / "acceptance.json").read_bytes())

    def test_module_only_generation_includes_source_notes_for_the_new_module(self):
        with tempfile.TemporaryDirectory() as directory:
            root = pathlib.Path(directory)
            build = "a" * 40 + "-12-1"
            signer = "b" * 64
            target, candidate, camera = root / "target", root / "candidate", root / "camera"
            for folder in (target, candidate, camera):
                folder.mkdir()
            (root / "lab-version.properties").write_text(
                "hostVersionCode=107\nhostVersionName=0.4.32\nmoduleIds=camera\n", encoding="ascii")
            core_contract = root / "core-sdk/src/main/resources/dexadvanced-core.properties"
            core_contract.parent.mkdir(parents=True)
            core_contract.write_text("coreVersion=1.4.1\ncoreApiVersion=2\ncatalogLegacyApi=1\n", encoding="ascii")
            old = dict(id="camera", title="Camera Viewer", description="View a camera.", version="0.1.0-dev.2",
                       releaseState="dev", distributionApproved=True, minSdk=26, minCoreApiVersion=2,
                       requiredCapabilities={}, resources=[], permissions=[], capabilities=[])
            new = {**old, "version": "0.1.0-dev.3", "releaseNotes": CAMERA_NOTES}
            catalog.write_json(camera / "module.json", new)
            for folder, module in ((target, old), (candidate, new)):
                with zipfile.ZipFile(folder / "DexAdvanced-base.apk", "w") as apk:
                    apk.writestr("classes.dex", "unchanged Base")
                with zipfile.ZipFile(folder / "DexAdvanced-camera.apk", "w") as apk:
                    apk.writestr("AndroidManifest.xml", "unchanged manifest")
                    apk.writestr("assets/dexadvanced/modules/camera.json", json.dumps(module))
            base = dict(schemaVersion=3, hostId="com.dexadvanced.app", sdkApiVersion=1, buildId=build,
                        hostVersionCode=107, hostVersionName="0.4.32", hostSigningSha256=signer,
                        signingMode="persistent", core={"coreApiVersion": 2, "coreVersion": "1.4.1",
                                                        "capabilities": {}},
                        base=catalog.apk_metadata(target, "DexAdvanced-base.apk"), releaseNotes=BASE_NOTES,
                        modules=[old | catalog.apk_metadata(target, "DexAdvanced-camera.apk")])
            catalog.write_json(target / "catalog.json", base)
            def fake_aapt(cmd, **_kwargs):
                if pathlib.Path(cmd[-1]).name == "DexAdvanced-base.apk":
                    return resource_table("com.dexadvanced.app", 0x7f)
                return resource_table("com.dexadvanced.app.camera", 0x85)
            with patch.object(catalog, "ROOT", root), patch.object(
                    catalog.subprocess, "check_output", side_effect=fake_aapt):
                catalog.generate_module(candidate, candidate / "DexAdvanced-base.apk", target, build, "camera",
                                        signer, "aapt2")
                catalog.generate(candidate, build, signer, "persistent")
            index = catalog.load_json(candidate / "index.json")
            self.assertEqual(INDEX_KEYS, set(index))
            self.assertEqual(CAMERA_NOTES, index["modules"][0]["releaseNotes"])
            combined = catalog.load_json(candidate / "catalog.json")
            self.assertEqual(CAMERA_NOTES, combined["modules"][0]["releaseNotes"])

    def test_module_only_aggregate_index_size_limit_preserves_the_previous_index(self):
        with tempfile.TemporaryDirectory() as directory:
            root = pathlib.Path(directory)
            build = "a" * 40 + "-12-1"
            signer = "b" * 64
            published = root / "catalog" / build
            published.mkdir(parents=True)
            modules = [dict(id=f"module{i}", version="1.0.0", releaseState="stable") for i in range(7)]
            base = dict(schemaVersion=3, hostId="com.dexadvanced.app", sdkApiVersion=1, buildId=build,
                        hostVersionCode=108, hostVersionName="0.4.33", hostSigningSha256=signer,
                        signingMode="persistent", core={"coreApiVersion": 2, "coreVersion": "1.4.1"},
                        base={"sha256": "d" * 64}, modules=modules)
            write_baseline_apks(published, base)
            catalog.write_json(published / "catalog.json", base)
            artifact = root / "artifact"
            artifact.mkdir()
            update_dir = root / "module-updates" / build

            def fake_aapt(cmd, **_kwargs):
                name = pathlib.Path(cmd[-1]).name
                for i in range(7):
                    if f"module{i}" in name:
                        pid = 0x80 + i
                        return resource_table(f"com.dexadvanced.app.module{i}", pid)
                return resource_table("com.dexadvanced.app", 0x7f)

            with patch.object(catalog.subprocess, "check_output", side_effect=fake_aapt):
                for i, previous in enumerate(modules):
                    filename = f"DexAdvanced-{previous['id']}.apk"
                    (artifact / filename).write_bytes(filename.encode("ascii"))
                    notes = {"version": "1.0.1", "releaseDate": "2026-12-17",
                             "translations": {"en": {"improvements": ["é" * 500] * 10}}}
                    updated = {**previous, "version": "1.0.1", "releaseNotes": notes,
                               **catalog.apk_metadata(artifact, filename)}
                    catalog.write_json(artifact / "index.json", catalog.module_index(base, [updated]))
                    if i < 6:
                        catalog.publish_module(artifact, root, build, previous["id"], signer, aapt2="aapt2")
                    else:
                        before = (update_dir / "index.json").read_bytes()
                        with self.assertRaisesRegex(ValueError, "65536"):
                            catalog.publish_module(artifact, root, build, previous["id"], signer, aapt2="aapt2")
                        self.assertEqual(before, (update_dir / "index.json").read_bytes())
                        self.assertFalse((update_dir / updated["sha256"]).exists())

    def test_approved_dev_preview_can_update_a_stable_module_without_affecting_catalog(self):
        with tempfile.TemporaryDirectory() as directory:
            root = pathlib.Path(directory)
            build = "a" * 40 + "-109-1"
            signer = "b" * 64
            target, candidate, module_dir = root / "target", root / "candidate", root / "displaycontrol"
            ota = root / "ota"
            for folder in (target, candidate, module_dir, ota / "catalog" / build):
                folder.mkdir(parents=True)
            (root / "lab-version.properties").write_text(
                "hostVersionCode=109\nhostVersionName=0.4.34\nmoduleIds=displaycontrol\n", encoding="ascii")
            core_contract = root / "core-sdk/src/main/resources/dexadvanced-core.properties"
            core_contract.parent.mkdir(parents=True)
            core_contract.write_text("coreVersion=1.4.1\ncoreApiVersion=2\ncatalogLegacyApi=1\n", encoding="ascii")
            old = dict(id="displaycontrol", title="Display Control", description="Manage displays.",
                       version="1.0.1", releaseState="stable", minSdk=31, minCoreApiVersion=1,
                       requiredCapabilities={}, resources=[], permissions=[], capabilities=[])
            new = {**old, "version": "1.1.0-dev.1", "releaseState": "dev", "distributionApproved": True}
            for folder, meta in ((target, old), (candidate, new)):
                with zipfile.ZipFile(folder / "DexAdvanced-base.apk", "w") as apk:
                    apk.writestr("classes.dex", "unchanged Base")
                with zipfile.ZipFile(folder / "DexAdvanced-displaycontrol.apk", "w") as apk:
                    apk.writestr("AndroidManifest.xml", "unchanged manifest")
                    apk.writestr("assets/dexadvanced/modules/displaycontrol.json", json.dumps(meta))
            base = dict(schemaVersion=3, hostId="com.dexadvanced.app", sdkApiVersion=1, buildId=build,
                        hostVersionCode=109, hostVersionName="0.4.34", hostSigningSha256=signer,
                        signingMode="persistent", core={"coreApiVersion": 2, "coreVersion": "1.4.1",
                                                        "capabilities": {}},
                        base=catalog.apk_metadata(target, "DexAdvanced-base.apk"),
                        modules=[old | catalog.apk_metadata(target, "DexAdvanced-displaycontrol.apk")])
            catalog.write_json(target / "catalog.json", base)
            catalog.write_json(ota / "catalog" / build / "catalog.json", base)
            for apk_path in target.glob("*.apk"):
                catalog.shutil.copyfile(apk_path, ota / "catalog" / build / apk_path.name)
            (ota / "latest.json").write_bytes(b"stable pointer")
            def fake_aapt(cmd, **_kwargs):
                if pathlib.Path(cmd[-1]).name == "DexAdvanced-base.apk":
                    return resource_table("com.dexadvanced.app", 0x7f)
                return resource_table("com.dexadvanced.app.displaycontrol", 0x81)

            # Without distributionApproved=True, stable -> dev is still rejected.
            unapproved = {k: v for k, v in new.items() if k != "distributionApproved"}
            catalog.write_json(module_dir / "module.json", unapproved)
            with zipfile.ZipFile(candidate / "DexAdvanced-displaycontrol.apk", "w") as apk:
                apk.writestr("AndroidManifest.xml", "unchanged manifest")
                apk.writestr("assets/dexadvanced/modules/displaycontrol.json", json.dumps(unapproved))
            with patch.object(catalog, "ROOT", root), patch.object(
                    catalog.subprocess, "check_output", side_effect=fake_aapt):
                with self.assertRaisesRegex(ValueError, "approved"):
                    catalog.generate_module(candidate, candidate / "DexAdvanced-base.apk", target, build,
                                            "displaycontrol", signer, "aapt2")
            with self.assertRaisesRegex(ValueError, "preview"):
                catalog.check_module_revision(old, new)

            # With distributionApproved=True, DEV publishes into dev-index.json while Stable index, catalog and latest stay untouched.
            catalog.write_json(module_dir / "module.json", new)
            with zipfile.ZipFile(candidate / "DexAdvanced-displaycontrol.apk", "w") as apk:
                apk.writestr("AndroidManifest.xml", "unchanged manifest")
                apk.writestr("assets/dexadvanced/modules/displaycontrol.json", json.dumps(new))
            with patch.object(catalog, "ROOT", root), patch.object(
                    catalog.subprocess, "check_output", side_effect=fake_aapt):
                catalog.generate_module(candidate, candidate / "DexAdvanced-base.apk", target, build,
                                        "displaycontrol", signer, "aapt2")
                catalog.publish_module(candidate, ota, build, "displaycontrol", signer, aapt2="aapt2")
            dev_index = catalog.load_json(ota / "module-updates" / build / "dev-index.json")
            self.assertEqual("1.1.0-dev.1", dev_index["modules"][0]["version"])
            self.assertEqual("dev", dev_index["modules"][0]["releaseState"])
            self.assertFalse((ota / "module-updates" / build / "index.json").exists())
            self.assertEqual("stable", catalog.load_json(ota / "catalog" / build / "catalog.json")["modules"][0]["releaseState"])
            self.assertEqual(b"stable pointer", (ota / "latest.json").read_bytes())

    def test_add_module_distinguishes_update_and_detects_package_id_collisions(self):
        with tempfile.TemporaryDirectory() as directory:
            root = pathlib.Path(directory)
            build = "a" * 40 + "-110-1"
            signer = "b" * 64
            target, candidate, mod_dir = root / "target", root / "candidate", root / "poc_dynamic"
            ota = root / "ota"
            for folder in (target, candidate, mod_dir, ota / "catalog" / build):
                folder.mkdir(parents=True)
            (root / "lab-version.properties").write_text(
                "hostVersionCode=110\nhostVersionName=0.4.35\nmoduleIds=displaycontrol\n", encoding="ascii")
            core_contract = root / "core-sdk/src/main/resources/dexadvanced-core.properties"
            core_contract.parent.mkdir(parents=True)
            core_contract.write_text("coreVersion=1.4.1\ncoreApiVersion=2\ncatalogLegacyApi=1\n", encoding="ascii")
            existing = dict(id="displaycontrol", title="Display Control", description="Manage displays.",
                            version="1.0.1", releaseState="stable", minSdk=31, minCoreApiVersion=1,
                            requiredCapabilities={}, resources=[], permissions=[], capabilities=[])
            new_mod = dict(
                id="poc_dynamic", title="PoC Dynamic", description="Dynamic test split",
                category="other", entryClass="com.dexadvanced.lab.poc.PocFeatureEntry",
                iconName="ic_menu", dependencies=["displaycontrol"],
                titleTranslations={"vi": "PoC Động", "en": "PoC Dynamic"},
                descriptionTranslations={"vi": "Module thử nghiệm động"},
                version="0.1.0-dev.1", releaseState="dev", distributionApproved=True,
                minSdk=31, minCoreApiVersion=2, requiredCapabilities={},
                resources=[], permissions=[], capabilities=["poc.verify"],
            )
            catalog.write_json(mod_dir / "module.json", new_mod)
            for folder in (target, candidate):
                with zipfile.ZipFile(folder / "DexAdvanced-base.apk", "w") as apk:
                    apk.writestr("classes.dex", "base-110")
                with zipfile.ZipFile(folder / "DexAdvanced-displaycontrol.apk", "w") as apk:
                    apk.writestr("AndroidManifest.xml", "dc manifest")
                    apk.writestr("assets/dexadvanced/modules/displaycontrol.json", json.dumps(existing))
            with zipfile.ZipFile(candidate / "DexAdvanced-poc_dynamic.apk", "w") as apk:
                apk.writestr("AndroidManifest.xml", "poc manifest")
                apk.writestr("assets/dexadvanced/modules/poc_dynamic.json", json.dumps(new_mod))
            base = dict(schemaVersion=3, hostId="com.dexadvanced.app", sdkApiVersion=1, buildId=build,
                        hostVersionCode=110, hostVersionName="0.4.35", hostSigningSha256=signer,
                        signingMode="persistent", core={"coreApiVersion": 2, "coreVersion": "1.4.1", "capabilities": {}},
                        base=catalog.apk_metadata(target, "DexAdvanced-base.apk"),
                        modules=[existing | catalog.apk_metadata(target, "DexAdvanced-displaycontrol.apk")])
            catalog.write_json(target / "catalog.json", base)
            catalog.write_json(ota / "catalog" / build / "catalog.json", base)
            catalog.shutil.copyfile(target / "DexAdvanced-base.apk", ota / "catalog" / build / "DexAdvanced-base.apk")
            catalog.shutil.copyfile(target / "DexAdvanced-displaycontrol.apk", ota / "catalog" / build / "DexAdvanced-displaycontrol.apk")
            (ota / "latest.json").write_bytes(b"stable pointer")

            def fake_aapt(cmd, **_kwargs):
                apk_name = pathlib.Path(cmd[-1]).name
                if "base" in apk_name:
                    return resource_table("com.dexadvanced.app", 0x7f)
                if "displaycontrol" in apk_name:
                    return resource_table("com.dexadvanced.app.displaycontrol", 0x80)
                return resource_table("com.dexadvanced.app.poc_dynamic", 0x81)

            with patch.object(catalog, "ROOT", root), patch.object(catalog.subprocess, "check_output", side_effect=fake_aapt):
                with self.assertRaisesRegex(ValueError, "ADD_MODULE"):
                    catalog.generate_module(candidate, candidate / "DexAdvanced-base.apk", target, build,
                                            "poc_dynamic", signer, "aapt2", allow_add=False)
                catalog.generate_module(candidate, candidate / "DexAdvanced-base.apk", target, build,
                                        "poc_dynamic", signer, "aapt2", allow_add=True)
                catalog.publish_module(candidate, ota, build, "poc_dynamic", signer, aapt2="aapt2")
            dev_index = catalog.load_json(ota / "module-updates" / build / "dev-index.json")
            self.assertEqual("poc_dynamic", dev_index["modules"][0]["id"])
            self.assertEqual(["displaycontrol"], dev_index["modules"][0]["dependencies"])
            self.assertFalse((ota / "module-updates" / build / "index.json").exists())
            self.assertEqual(b"stable pointer", (ota / "latest.json").read_bytes())

            # Package ID collision with existing split must fail.
            def colliding_aapt(cmd, **_kwargs):
                apk_name = pathlib.Path(cmd[-1]).name
                if "base" in apk_name:
                    return resource_table("com.dexadvanced.app", 0x7f)
                return resource_table("com.dexadvanced.app.collision", 0x80)

            with patch.object(catalog, "ROOT", root), patch.object(
                    catalog.subprocess, "check_output", side_effect=colliding_aapt):
                with self.assertRaisesRegex(ValueError, "collision"):
                    catalog.generate_module(candidate, candidate / "DexAdvanced-base.apk", target, build,
                                            "poc_dynamic", signer, "aapt2", allow_add=True)

    def test_dual_channel_stable_and_dev_coexist_without_overwriting(self):
        with tempfile.TemporaryDirectory() as directory:
            root = pathlib.Path(directory)
            build = "a" * 40 + "-121-1"
            signer = "b" * 64
            published = root / "catalog" / build
            published.mkdir(parents=True)
            base_wp = dict(id="dexwallpaper", version="0.2.2", releaseState="stable")
            base_dc = dict(id="displaycontrol", version="1.2.0", releaseState="stable")
            base = dict(schemaVersion=3, hostId="com.dexadvanced.app", sdkApiVersion=1, buildId=build,
                        hostVersionCode=121, hostVersionName="0.4.37", hostSigningSha256=signer,
                        signingMode="persistent", core={"coreApiVersion": 2, "coreVersion": "1.4.1"},
                        base={"sha256": "d" * 64}, modules=[base_wp, base_dc])
            write_baseline_apks(published, base)
            catalog.write_json(published / "catalog.json", base)
            (root / "latest.json").write_bytes(b"stable latest untouched")

            def fake_aapt(cmd, **_kwargs):
                apk_name = pathlib.Path(cmd[-1]).name
                if "dexwallpaper" in apk_name:
                    return resource_table("com.dexadvanced.app.dexwallpaper", 0x86)
                if "displaycontrol" in apk_name:
                    return resource_table("com.dexadvanced.app.displaycontrol", 0x81)
                return resource_table("com.dexadvanced.app", 0x7f)

            def publish_version(module_id, version, release_state, approved=True, body=b""):
                art = root / f"art_{module_id}_{version}"
                art.mkdir(parents=True, exist_ok=True)
                apk_name = f"DexAdvanced-{module_id}.apk"
                meta = {"id": module_id, "version": version, "releaseState": release_state}
                if release_state != "stable" and approved:
                    meta["distributionApproved"] = True
                with zipfile.ZipFile(art / apk_name, "w") as z:
                    z.writestr(f"assets/dexadvanced/modules/{module_id}.json", json.dumps(meta))
                    z.writestr("classes.dex", body or version.encode())
                entry = {
                    "id": module_id,
                    "version": version,
                    "releaseState": release_state,
                    **catalog.apk_metadata(art, apk_name),
                }
                catalog.write_json(art / "index.json", catalog.module_index(base, [entry]))
                with patch.object(catalog.subprocess, "check_output", side_effect=fake_aapt):
                    catalog.publish_module(art, root, build, module_id, signer, aapt2="aapt2")
                return entry

            # 1. Publish Stable 0.2.3 -> index.json
            stable_023 = publish_version("dexwallpaper", "0.2.3", "stable")
            # 2. Publish DEV 0.2.4-dev.1 -> dev-index.json (must NOT overwrite index.json!)
            dev_024_1 = publish_version("dexwallpaper", "0.2.4-dev.1", "dev")
            # 3. Publish another module in both channels -> must NOT erase dexwallpaper
            dc_stable = publish_version("displaycontrol", "1.2.1", "stable")
            dc_dev = publish_version("displaycontrol", "1.3.0-beta.1", "beta")
            # 4. Publish newer Stable 0.2.4 -> index.json (must NOT overwrite dev-index.json!)
            stable_024 = publish_version("dexwallpaper", "0.2.4", "stable")

            stable_idx = catalog.load_json(root / "module-updates" / build / "index.json")
            dev_idx = catalog.load_json(root / "module-updates" / build / "dev-index.json")

            self.assertEqual(
                {"dexwallpaper": ("0.2.4", "stable"), "displaycontrol": ("1.2.1", "stable")},
                {m["id"]: (m["version"], m["releaseState"]) for m in stable_idx["modules"]},
            )
            self.assertEqual(
                {"dexwallpaper": ("0.2.4-dev.1", "dev"), "displaycontrol": ("1.3.0-beta.1", "beta")},
                {m["id"]: (m["version"], m["releaseState"]) for m in dev_idx["modules"]},
            )
            # All previously published APKs remain preserved by SHA-256
            for entry in (stable_023, dev_024_1, dc_stable, dc_dev, stable_024):
                apk_file = root / "module-updates" / build / entry["sha256"] / f"DexAdvanced-{entry['id']}.apk"
                self.assertTrue(apk_file.is_file())
            self.assertEqual(b"stable latest untouched", (root / "latest.json").read_bytes())

            # Unapproved DEV preview must be rejected
            with self.assertRaisesRegex(ValueError, "distributionApproved"):
                publish_version("dexwallpaper", "0.2.4-dev.2", "dev", approved=False)


class ResourcePackageIdCollisionTest(unittest.TestCase):
    REAL_BUILD_ID = "1f0bffcdc82e489b4ead9bd797414e4a15d43b24-52452036548-1"
    SIGNER = "a" * 64

    def _setup_env(self, root, build=None, bundled_ids=("bypass", "displaycontrol")):
        build = build or self.REAL_BUILD_ID
        base_dir = root / "ota" / "catalog" / build
        base_dir.mkdir(parents=True)
        (root / "ota" / "latest.json").write_bytes(b"immutable-latest")
        (root / "lab-version.properties").write_text(
            f"hostVersionCode=122\nhostVersionName=0.4.37\nmoduleIds={','.join(bundled_ids)}\n",
            encoding="ascii",
        )
        core_contract = root / "core-sdk/src/main/resources/dexadvanced-core.properties"
        core_contract.parent.mkdir(parents=True)
        core_contract.write_text("coreVersion=1.4.1\ncoreApiVersion=2\ncatalogLegacyApi=1\n", encoding="ascii")

        with zipfile.ZipFile(base_dir / "DexAdvanced-base.apk", "w") as z:
            z.writestr("classes.dex", "base-122")

        bundled_entries = []
        pkg_map = {str(base_dir / "DexAdvanced-base.apk"): ("com.dexadvanced.app", "0x7f")}
        for idx, mod_id in enumerate(bundled_ids):
            meta = dict(
                id=mod_id, title=mod_id.title(), description=f"{mod_id} module",
                version="1.0.0", releaseState="stable", minSdk=31, minCoreApiVersion=2,
                requiredCapabilities={}, resources=[], permissions=[], capabilities=[],
            )
            apk_path = base_dir / f"DexAdvanced-{mod_id}.apk"
            with zipfile.ZipFile(apk_path, "w") as z:
                z.writestr("AndroidManifest.xml", f"{mod_id}-manifest")
                z.writestr(f"assets/dexadvanced/modules/{mod_id}.json", json.dumps(meta))
            bundled_entries.append(meta | catalog.apk_metadata(base_dir, apk_path.name))
            pkg_map[str(apk_path)] = (f"com.dexadvanced.app.{mod_id}", f"0x{0x80 + idx:02x}")

        base = dict(
            schemaVersion=3, hostId="com.dexadvanced.app", sdkApiVersion=1, buildId=build,
            hostVersionCode=122, hostVersionName="0.4.37", hostSigningSha256=self.SIGNER,
            signingMode="persistent", core={"coreApiVersion": 2, "coreVersion": "1.4.1", "capabilities": {}},
            base=catalog.apk_metadata(base_dir, "DexAdvanced-base.apk"),
            modules=bundled_entries,
        )
        catalog.write_json(base_dir / "catalog.json", base)
        return build, base, base_dir, root / "ota", pkg_map

    def _make_candidate(self, root, base, mod_id, version, release_state, pkg_id, pkg_map, body=None):
        art = root / f"cand_{mod_id}_{version}_{pkg_id}"
        art.mkdir(parents=True, exist_ok=True)
        meta = dict(
            id=mod_id, title=mod_id.title(), description=f"{mod_id} module",
            version=version, releaseState=release_state, minSdk=31, minCoreApiVersion=2,
            requiredCapabilities={}, resources=[], permissions=[], capabilities=[],
        )
        if release_state != "stable":
            meta["distributionApproved"] = True
        mod_dir = root / mod_id
        mod_dir.mkdir(exist_ok=True)
        catalog.write_json(mod_dir / "module.json", meta)
        apk_path = art / f"DexAdvanced-{mod_id}.apk"
        with zipfile.ZipFile(apk_path, "w") as z:
            z.writestr("AndroidManifest.xml", f"{mod_id}-manifest")
            z.writestr(f"assets/dexadvanced/modules/{mod_id}.json", json.dumps(meta))
            z.writestr("classes.dex", body or f"{mod_id}-{version}-{pkg_id}".encode())
        entry = meta | catalog.apk_metadata(art, apk_path.name)
        catalog.write_json(art / "index.json", catalog.module_index(base, [entry]))
        pkg_map[str(apk_path)] = (f"com.dexadvanced.app.{mod_id}", pkg_id)
        # Also map the published copy path under ota/module-updates/<build>/<sha>/<apk>
        pub_path = root / "ota" / "module-updates" / base["buildId"] / entry["sha256"] / apk_path.name
        pkg_map[str(pub_path)] = (f"com.dexadvanced.app.{mod_id}", pkg_id)
        return art, entry

    def _aapt_from_map(self, pkg_map):
        def fake_aapt(cmd, **_kwargs):
            key = str(pathlib.Path(cmd[-1]))
            if key not in pkg_map:
                raise subprocess.CalledProcessError(1, cmd)
            pkg_name, pkg_id = pkg_map[key]
            if pkg_name is None:
                return ""
            if pkg_name == "MISMATCH":
                return f"Package name=com.dexadvanced.app.bad id={pkg_id.removeprefix('0x')}\n  resource 0x99010001 string/x\n"
            hex_no_prefix = pkg_id.removeprefix("0x")
            return f"Package name={pkg_name} id={hex_no_prefix}\n  resource 0x{hex_no_prefix}010001 string/title\n"
        return fake_aapt

    def test_rejects_collision_with_base_bundled_stable_and_dev_modules(self):
        with tempfile.TemporaryDirectory() as td:
            root = pathlib.Path(td)
            build, base, _, ota, pkg_map = self._setup_env(root)
            fake_aapt = self._aapt_from_map(pkg_map)

            # Publish Stable workspace at 0x89 and DEV alpha_mod at 0x8b
            ws_art, _ = self._make_candidate(root, base, "workspace", "0.1.0", "stable", "0x89", pkg_map)
            dev_art, _ = self._make_candidate(root, base, "alpha_mod", "0.1.0-dev.1", "dev", "0x8b", pkg_map)
            with patch.object(catalog, "ROOT", root), patch.object(catalog.subprocess, "check_output", side_effect=fake_aapt):
                catalog.publish_module(ws_art, ota, build, "workspace", self.SIGNER, aapt2="aapt2")
                catalog.publish_module(dev_art, ota, build, "alpha_mod", self.SIGNER, aapt2="aapt2")

                # 1. Collides with Base-bundled bypass (0x80) -> REJECTED
                bad_base, _ = self._make_candidate(root, base, "mod_a", "0.1.0-dev.1", "dev", "0x80", pkg_map)
                with self.assertRaisesRegex(ValueError, "collision"):
                    catalog.publish_module(bad_base, ota, build, "mod_a", self.SIGNER, aapt2="aapt2")

                # 2. Collides with independently published Stable workspace (0x89) -> REJECTED even on DEV channel!
                bad_stable, _ = self._make_candidate(root, base, "mod_b", "0.1.0-dev.1", "dev", "0x89", pkg_map)
                with self.assertRaisesRegex(ValueError, "collision"):
                    catalog.publish_module(bad_stable, ota, build, "mod_b", self.SIGNER, aapt2="aapt2")

                # 3. Collides with independently published DEV alpha_mod (0x8b) -> REJECTED even on Stable channel!
                bad_dev, _ = self._make_candidate(root, base, "mod_c", "0.1.0", "stable", "0x8b", pkg_map)
                with self.assertRaisesRegex(ValueError, "collision"):
                    catalog.publish_module(bad_dev, ota, build, "mod_c", self.SIGNER, aapt2="aapt2")

                # 4. Different module with unique ID (0x8c) -> ACCEPTED!
                good_mod, _ = self._make_candidate(root, base, "mod_d", "0.1.0-dev.1", "dev", "0x8c", pkg_map)
                catalog.publish_module(good_mod, ota, build, "mod_d", self.SIGNER, aapt2="aapt2")

            reservations = catalog.load_json(ota / "module-updates" / build / catalog.RESOURCE_PACKAGE_IDS_FILE)
            self.assertEqual("0x89", reservations["allocations"]["workspace"]["packageId"])
            self.assertEqual("0x8b", reservations["allocations"]["alpha_mod"]["packageId"])
            self.assertEqual("0x8c", reservations["allocations"]["mod_d"]["packageId"])

    def test_same_module_stable_and_dev_share_id_and_ordinary_update_cannot_change_id(self):
        with tempfile.TemporaryDirectory() as td:
            root = pathlib.Path(td)
            build, base, _, ota, pkg_map = self._setup_env(root)
            fake_aapt = self._aapt_from_map(pkg_map)

            ws_stable, _ = self._make_candidate(root, base, "workspace", "0.1.0", "stable", "0x89", pkg_map)
            ws_dev, _ = self._make_candidate(root, base, "workspace", "0.2.0-dev.1", "dev", "0x89", pkg_map)
            ws_bad_shift, _ = self._make_candidate(root, base, "workspace", "0.2.0-dev.2", "dev", "0x8e", pkg_map)
            with patch.object(catalog, "ROOT", root), patch.object(catalog.subprocess, "check_output", side_effect=fake_aapt):
                # Stable and DEV of the SAME module share 0x89 cleanly
                catalog.publish_module(ws_stable, ota, build, "workspace", self.SIGNER, aapt2="aapt2")
                catalog.publish_module(ws_dev, ota, build, "workspace", self.SIGNER, aapt2="aapt2")
                # Unintended ID change during ordinary update MUST be rejected
                with self.assertRaisesRegex(ValueError, "package ID change"):
                    catalog.publish_module(ws_bad_shift, ota, build, "workspace", self.SIGNER, aapt2="aapt2")

    def test_gamemapper_one_time_dev3_repair_preserves_workspace_and_locks_0x8a(self):
        with tempfile.TemporaryDirectory() as td:
            root = pathlib.Path(td)
            build, base, base_dir, ota, pkg_map = self._setup_env(root, build=self.REAL_BUILD_ID)
            fake_aapt = self._aapt_from_map(pkg_map)
            ota_dir = ota / "module-updates" / build
            ota_dir.mkdir(parents=True)

            # Seed real-world pre-fix state: workspace Stable 0.1.0 (0x89) + colliding gamemapper DEV2 (0x89)
            ws_art, ws_entry = self._make_candidate(root, base, "workspace", "0.1.0", "stable", "0x89", pkg_map)
            gm2_art, gm2_entry = self._make_candidate(root, base, "gamemapper", "0.1.0-dev.2", "dev", "0x89", pkg_map)
            for art, entry, idx_name in ((ws_art, ws_entry, "index.json"), (gm2_art, gm2_entry, "dev-index.json")):
                sha_dir = ota_dir / entry["sha256"]
                sha_dir.mkdir(parents=True, exist_ok=True)
                catalog.shutil.copyfile(art / entry["filename"], sha_dir / entry["filename"])
                catalog.write_json(ota_dir / idx_name, catalog.module_index(base, [entry]))
            workspace_stable_before = (ota_dir / "index.json").read_bytes()

            # Candidate DEV3 metadata for resolve-package-id
            gm3_art, _ = self._make_candidate(root, base, "gamemapper", "0.1.0-dev.3", "dev", "0x8a", pkg_map)
            with patch.object(catalog, "ROOT", root), patch.object(catalog.subprocess, "check_output", side_effect=fake_aapt):
                # Deterministic resolver assigns 0x8a for Game Mapper DEV3 repair
                resolved = catalog.resolve_module_package_id(base_dir, build, "gamemapper", "aapt2", ota_dir=ota_dir)
                self.assertEqual("0x8a", resolved)

                # Publish DEV3 at 0x8a -> SUCCEEDS, preserves Workspace Manager 0x89 untouched!
                catalog.publish_module(gm3_art, ota, build, "gamemapper", self.SIGNER, aapt2="aapt2")
                self.assertEqual(workspace_stable_before, (ota_dir / "index.json").read_bytes())

                # Subsequent Game Mapper DEV4/Stable MUST keep 0x8a (cannot shift to 0x8b!)
                gm4_bad, _ = self._make_candidate(root, base, "gamemapper", "0.1.0-dev.4", "dev", "0x8b", pkg_map)
                with self.assertRaisesRegex(ValueError, "package ID change"):
                    catalog.publish_module(gm4_bad, ota, build, "gamemapper", self.SIGNER, aapt2="aapt2")

                gm_stable, _ = self._make_candidate(root, base, "gamemapper", "0.1.0", "stable", "0x8a", pkg_map)
                catalog.publish_module(gm_stable, ota, build, "gamemapper", self.SIGNER, aapt2="aapt2")

            reservations = catalog.load_json(ota_dir / catalog.RESOURCE_PACKAGE_IDS_FILE)
            self.assertEqual("0x89", reservations["allocations"]["workspace"]["packageId"])
            self.assertEqual("0x8a", reservations["allocations"]["gamemapper"]["packageId"])
            # Installing Workspace Manager + Game Mapper together has zero collision!
            self.assertNotEqual(
                reservations["allocations"]["workspace"]["packageId"],
                reservations["allocations"]["gamemapper"]["packageId"],
            )

    def test_prevents_reuse_of_retired_and_previously_reserved_ids(self):
        with tempfile.TemporaryDirectory() as td:
            root = pathlib.Path(td)
            build, base, base_dir, ota, pkg_map = self._setup_env(root)
            fake_aapt = self._aapt_from_map(pkg_map)
            ota_dir = ota / "module-updates" / build
            ota_dir.mkdir(parents=True)
            # Reserve 0x82 in allocations and retire 0x83 even though neither is currently in index.json/dev-index.json
            (ota_dir / catalog.RESOURCE_PACKAGE_IDS_FILE).write_bytes(
                catalog.encode_resource_reservations(
                    build,
                    {"legacy_mod": {"packageId": "0x82", "resourcePackage": "com.dexadvanced.app.legacy_mod", "source": "ota"}},
                    {"0x83": {"moduleId": "retired_mod", "reason": "APK may still be installed on user devices"}},
                )
            )
            new_art, _ = self._make_candidate(root, base, "fresh_mod", "0.1.0-dev.1", "dev", "0x84", pkg_map)
            with patch.object(catalog, "ROOT", root), patch.object(catalog.subprocess, "check_output", side_effect=fake_aapt):
                # Must skip 0x80 (bypass), 0x81 (displaycontrol), 0x82 (reserved), 0x83 (retired) -> 0x84!
                self.assertEqual(
                    "0x84",
                    catalog.resolve_module_package_id(base_dir, build, "fresh_mod", "aapt2", ota_dir=ota_dir),
                )
                # Attempting to publish using retired 0x83 or reserved 0x82 MUST fail
                bad_retired, _ = self._make_candidate(root, base, "fresh_mod", "0.1.0-dev.1", "dev", "0x83", pkg_map)
                with self.assertRaisesRegex(ValueError, "retired"):
                    catalog.publish_module(bad_retired, ota, build, "fresh_mod", self.SIGNER, aapt2="aapt2")
                bad_reserved, _ = self._make_candidate(root, base, "fresh_mod", "0.1.0-dev.1", "dev", "0x82", pkg_map)
                with self.assertRaisesRegex(ValueError, "collision"):
                    catalog.publish_module(bad_reserved, ota, build, "fresh_mod", self.SIGNER, aapt2="aapt2")
                catalog.publish_module(new_art, ota, build, "fresh_mod", self.SIGNER, aapt2="aapt2")

    def test_concurrent_publications_cannot_allocate_same_id(self):
        with tempfile.TemporaryDirectory() as td:
            root = pathlib.Path(td)
            build, base, base_dir, ota, pkg_map = self._setup_env(root)
            fake_aapt = self._aapt_from_map(pkg_map)
            ota_dir = ota / "module-updates" / build
            ota_dir.mkdir(parents=True)

            # Simulate two concurrent build jobs both resolving 0x82 before either publishes
            art_a, _ = self._make_candidate(root, base, "mod_first", "0.1.0-dev.1", "dev", "0x82", pkg_map)
            art_b, _ = self._make_candidate(root, base, "mod_second", "0.1.0-dev.1", "dev", "0x82", pkg_map)

            with patch.object(catalog, "ROOT", root), patch.object(catalog.subprocess, "check_output", side_effect=fake_aapt):
                # First publisher acquires catalog lock and publishes 0x82
                catalog.publish_module(art_a, ota, build, "mod_first", self.SIGNER, aapt2="aapt2")
                before_dev = (ota_dir / "dev-index.json").read_bytes()
                before_res = (ota_dir / catalog.RESOURCE_PACKAGE_IDS_FILE).read_bytes()

                # Second concurrent publisher re-reads under catalog lock and MUST be rejected cleanly!
                with self.assertRaisesRegex(ValueError, "collision"):
                    catalog.publish_module(art_b, ota, build, "mod_second", self.SIGNER, aapt2="aapt2")
                self.assertEqual(before_dev, (ota_dir / "dev-index.json").read_bytes())
                self.assertEqual(before_res, (ota_dir / catalog.RESOURCE_PACKAGE_IDS_FILE).read_bytes())

    def test_missing_baseline_apks_block_resolution_and_publication(self):
        for filename in ("DexAdvanced-base.apk", "DexAdvanced-displaycontrol.apk"):
            for with_reservations in (False, True):
                with self.subTest(filename=filename, reservations=with_reservations), tempfile.TemporaryDirectory() as td:
                    root = pathlib.Path(td)
                    build, base, base_dir, ota, pkg_map = self._setup_env(root)
                    art, _ = self._make_candidate(root, base, "new_mod", "0.1.0-dev.1", "dev", "0x81", pkg_map)
                    ota_dir = ota / "module-updates" / build
                    reservation = ota_dir / catalog.RESOURCE_PACKAGE_IDS_FILE
                    fake_aapt = self._aapt_from_map(pkg_map)
                    if with_reservations:
                        # A reservation alone must never substitute for an actual baseline APK.
                        with patch.object(catalog.subprocess, "check_output", side_effect=fake_aapt):
                            registry = catalog.collect_resource_package_registry(base, base_dir, ota_dir, "aapt2")
                        ota_dir.mkdir(parents=True)
                        reservation.write_bytes(catalog.encode_resource_reservations(build, registry["byModule"], {}))
                    (base_dir / filename).unlink()
                    before = {p.relative_to(ota): p.read_bytes() for p in ota.rglob("*") if p.is_file()}
                    with patch.object(catalog, "ROOT", root), patch.object(catalog.subprocess, "check_output", side_effect=fake_aapt):
                        with self.assertRaisesRegex(ValueError, f"{filename}: APK missing"):
                            catalog.resolve_module_package_id(base_dir, build, "new_mod", "aapt2", ota_dir)
                        with self.assertRaisesRegex(ValueError, f"{filename}: APK missing"):
                            catalog.publish_module(art, ota, build, "new_mod", self.SIGNER, aapt2="aapt2")
                    self.assertEqual(before, {p.relative_to(ota): p.read_bytes() for p in ota.rglob("*") if p.is_file()})

    def test_generation_requires_all_bundled_apks_even_without_ota_directory(self):
        for allow_add, module_id, pkg_id in ((True, "new_mod", "0x82"), (False, "bypass", "0x80")):
            with self.subTest(allow_add=allow_add), tempfile.TemporaryDirectory() as td:
                root = pathlib.Path(td)
                build, base, base_dir, _, pkg_map = self._setup_env(root)
                art, _ = self._make_candidate(root, base, module_id, "1.0.1", "stable", pkg_id, pkg_map)
                rebuilt_base = art / "DexAdvanced-base.apk"
                catalog.shutil.copyfile(base_dir / rebuilt_base.name, rebuilt_base)
                pkg_map[str(rebuilt_base)] = ("com.dexadvanced.app", "0x7f")
                # Generation must not rely on a later publication check.
                (base_dir / "DexAdvanced-displaycontrol.apk").unlink()
                self.assertFalse((base_dir / "ota").exists())
                (art / "index.json").unlink()
                with patch.object(catalog, "ROOT", root), patch.object(catalog.subprocess, "check_output", side_effect=self._aapt_from_map(pkg_map)):
                    with self.assertRaisesRegex(ValueError, "DexAdvanced-displaycontrol.apk: APK missing"):
                        catalog.generate_module(art, rebuilt_base, base_dir, build, module_id, self.SIGNER, "aapt2", allow_add=allow_add)
                self.assertFalse((art / "index.json").exists())

    def test_corrupted_baseline_apks_block_resolution_and_publication(self):
        for filename in ("DexAdvanced-base.apk", "DexAdvanced-displaycontrol.apk"):
            with self.subTest(filename=filename), tempfile.TemporaryDirectory() as td:
                root = pathlib.Path(td)
                build, base, base_dir, ota, pkg_map = self._setup_env(root)
                art, _ = self._make_candidate(root, base, "new_mod", "0.1.0-dev.1", "dev", "0x82", pkg_map)
                path = base_dir / filename
                data = path.read_bytes()
                path.write_bytes(bytes([data[0] ^ 1]) + data[1:])  # same size, different SHA-256
                with patch.object(catalog, "ROOT", root), patch.object(catalog.subprocess, "check_output", side_effect=self._aapt_from_map(pkg_map)):
                    with self.assertRaisesRegex(ValueError, f"{filename} does not match catalog"):
                        catalog.resolve_module_package_id(base_dir, build, "new_mod", "aapt2")
                    with self.assertRaisesRegex(ValueError, f"{filename} does not match catalog"):
                        catalog.publish_module(art, ota, build, "new_mod", self.SIGNER, aapt2="aapt2")
                self.assertFalse((ota / "module-updates").exists())

    def test_unreadable_baseline_blocks_publication(self):
        for filename in ("DexAdvanced-base.apk", "DexAdvanced-displaycontrol.apk"):
            with self.subTest(filename=filename), tempfile.TemporaryDirectory() as td:
                root = pathlib.Path(td)
                build, base, base_dir, ota, pkg_map = self._setup_env(root)
                art, _ = self._make_candidate(root, base, "new_mod", "0.1.0-dev.1", "dev", "0x82", pkg_map)
                del pkg_map[str(base_dir / filename)]
                with patch.object(catalog.subprocess, "check_output", side_effect=self._aapt_from_map(pkg_map)):
                    with self.assertRaisesRegex(ValueError, f"{filename}: failed to inspect"):
                        catalog.publish_module(art, ota, build, "new_mod", self.SIGNER, aapt2="aapt2")
                self.assertFalse((ota / "module-updates").exists())

    def test_missing_or_corrupt_published_ota_apks_block_other_publications(self):
        for state in ("stable", "dev"):
            for damage in ("missing", "corrupt"):
                with self.subTest(state=state, damage=damage), tempfile.TemporaryDirectory() as td:
                    root = pathlib.Path(td)
                    build, base, base_dir, ota, pkg_map = self._setup_env(root)
                    version = "0.1.0" if state == "stable" else "0.1.0-dev.1"
                    first, entry = self._make_candidate(root, base, "first_mod", version, state, "0x82", pkg_map)
                    second, _ = self._make_candidate(root, base, "new_mod", "0.1.0-dev.1", "dev", "0x83", pkg_map)
                    ota_dir = ota / "module-updates" / build
                    with patch.object(catalog, "ROOT", root), patch.object(catalog.subprocess, "check_output", side_effect=self._aapt_from_map(pkg_map)):
                        catalog.publish_module(first, ota, build, "first_mod", self.SIGNER, aapt2="aapt2")
                        published = ota_dir / entry["sha256"] / entry["filename"]
                        if damage == "missing":
                            published.unlink()
                        else:
                            data = published.read_bytes()
                            published.write_bytes(bytes([data[0] ^ 1]) + data[1:])
                        before = {p.relative_to(ota): p.read_bytes() for p in ota.rglob("*") if p.is_file()}
                        with self.assertRaisesRegex(ValueError, "missing OTA APK|does not match catalog"):
                            catalog.resolve_module_package_id(base_dir, build, "new_mod", "aapt2", ota_dir)
                        with self.assertRaisesRegex(ValueError, "missing OTA APK|does not match catalog"):
                            catalog.publish_module(second, ota, build, "new_mod", self.SIGNER, aapt2="aapt2")
                        self.assertEqual(before, {p.relative_to(ota): p.read_bytes() for p in ota.rglob("*") if p.is_file()})

    def test_header_only_resource_table_and_out_of_range_dynamic_id_are_rejected(self):
        with tempfile.TemporaryDirectory() as td:
            root = pathlib.Path(td)
            build, base, _, ota, pkg_map = self._setup_env(root)
            art, entry = self._make_candidate(root, base, "new_mod", "0.1.0-dev.1", "dev", "0x82", pkg_map)
            apk = art / entry["filename"]
            def header_only(cmd, **kwargs):
                if pathlib.Path(cmd[-1]) == apk:
                    return "Package name=com.dexadvanced.app.new_mod id=82\n"
                return self._aapt_from_map(pkg_map)(cmd, **kwargs)
            with patch.object(catalog.subprocess, "check_output", side_effect=header_only):
                with self.assertRaisesRegex(ValueError, "malformed"):
                    catalog.publish_module(art, ota, build, "new_mod", self.SIGNER, aapt2="aapt2")
            pkg_map[str(apk)] = ("com.dexadvanced.app.new_mod", "0x70")
            with patch.object(catalog.subprocess, "check_output", side_effect=self._aapt_from_map(pkg_map)):
                with self.assertRaisesRegex(ValueError, "outside the dynamic split range"):
                    catalog.publish_module(art, ota, build, "new_mod", self.SIGNER, aapt2="aapt2")
            self.assertFalse((ota / "module-updates").exists())

    def test_rejects_missing_malformed_or_unverifiable_resource_tables(self):
        with tempfile.TemporaryDirectory() as td:
            root = pathlib.Path(td)
            build, base, _, ota, pkg_map = self._setup_env(root)
            art, entry = self._make_candidate(root, base, "broken_mod", "0.1.0-dev.1", "dev", "0x82", pkg_map)
            apk_key = str(art / entry["filename"])

            # Missing aapt2 argument -> rejected
            with self.assertRaisesRegex(ValueError, "aapt2"):
                catalog.publish_module(art, ota, build, "broken_mod", self.SIGNER, aapt2=None)

            # Empty resource table -> rejected
            pkg_map[apk_key] = (None, "0x82")
            with patch.object(catalog.subprocess, "check_output", side_effect=self._aapt_from_map(pkg_map)):
                with self.assertRaisesRegex(ValueError, "malformed"):
                    catalog.publish_module(art, ota, build, "broken_mod", self.SIGNER, aapt2="aapt2")

            # Mismatched resource ID prefix (0x99 vs package 0x82) -> rejected
            pkg_map[apk_key] = ("MISMATCH", "0x82")
            with patch.object(catalog.subprocess, "check_output", side_effect=self._aapt_from_map(pkg_map)):
                with self.assertRaisesRegex(ValueError, "does not match package ID"):
                    catalog.publish_module(art, ota, build, "broken_mod", self.SIGNER, aapt2="aapt2")

            # aapt2 execution failure -> rejected
            del pkg_map[apk_key]
            with patch.object(catalog.subprocess, "check_output", side_effect=self._aapt_from_map(pkg_map)):
                with self.assertRaisesRegex(ValueError, "failed to inspect"):
                    catalog.publish_module(art, ota, build, "broken_mod", self.SIGNER, aapt2="aapt2")

