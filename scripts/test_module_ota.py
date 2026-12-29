import importlib.util
import json
import pathlib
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
            catalog.write_json(published / "catalog.json", base)
            original_catalog = (published / "catalog.json").read_bytes()
            (root / "latest.json").write_bytes(b"original latest pointer")
            (root / "acceptance.json").write_bytes(b"original acceptance pointer")
            artifact = root / "artifact"
            artifact.mkdir()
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
                        catalog.publish_module(artifact, root, build, module_id, signer)
                    self.assertFalse((root / "module-updates").exists())
                    candidate["releaseNotes"] = CAMERA_NOTES
                catalog.write_json(artifact / "index.json", catalog.module_index(base, [candidate]))
                catalog.publish_module(artifact, root, build, module_id, signer)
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
            resource_dump = "Package name=com.dexadvanced.app id=7f\n  resource 0x7f0a0001 string/camera_title\n"
            with patch.object(catalog, "ROOT", root), patch.object(
                    catalog.subprocess, "check_output", return_value=resource_dump):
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
            catalog.write_json(published / "catalog.json", base)
            artifact = root / "artifact"
            artifact.mkdir()
            update_dir = root / "module-updates" / build
            for i, previous in enumerate(modules):
                filename = f"DexAdvanced-{previous['id']}.apk"
                (artifact / filename).write_bytes(filename.encode("ascii"))
                notes = {"version": "1.0.1", "releaseDate": "2026-12-17",
                         "translations": {"en": {"improvements": ["é" * 500] * 10}}}
                updated = {**previous, "version": "1.0.1", "releaseNotes": notes,
                           **catalog.apk_metadata(artifact, filename)}
                catalog.write_json(artifact / "index.json", catalog.module_index(base, [updated]))
                if i < 6:
                    catalog.publish_module(artifact, root, build, previous["id"], signer)
                else:
                    before = (update_dir / "index.json").read_bytes()
                    with self.assertRaisesRegex(ValueError, "65536"):
                        catalog.publish_module(artifact, root, build, previous["id"], signer)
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
            (ota / "latest.json").write_bytes(b"stable pointer")
            resource_dump = "Package name=com.dexadvanced.app id=7f\n  resource 0x7f0a0001 string/dc_title\n"

            # Without distributionApproved=True, stable -> dev is still rejected.
            unapproved = {k: v for k, v in new.items() if k != "distributionApproved"}
            catalog.write_json(module_dir / "module.json", unapproved)
            with zipfile.ZipFile(candidate / "DexAdvanced-displaycontrol.apk", "w") as apk:
                apk.writestr("AndroidManifest.xml", "unchanged manifest")
                apk.writestr("assets/dexadvanced/modules/displaycontrol.json", json.dumps(unapproved))
            with patch.object(catalog, "ROOT", root), patch.object(
                    catalog.subprocess, "check_output", return_value=resource_dump):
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
                    catalog.subprocess, "check_output", return_value=resource_dump):
                catalog.generate_module(candidate, candidate / "DexAdvanced-base.apk", target, build,
                                        "displaycontrol", signer, "aapt2")
            catalog.publish_module(candidate, ota, build, "displaycontrol", signer)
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
            catalog.shutil.copyfile(target / "DexAdvanced-displaycontrol.apk", ota / "catalog" / build / "DexAdvanced-displaycontrol.apk")
            (ota / "latest.json").write_bytes(b"stable pointer")

            def fake_aapt(cmd, **_kwargs):
                apk_name = pathlib.Path(cmd[-1]).name
                if "base" in apk_name:
                    return "Package name=com.dexadvanced.app id=7f\n"
                if "displaycontrol" in apk_name:
                    return "Package name=com.dexadvanced.app.displaycontrol id=7e\n"
                return "Package name=com.dexadvanced.app.poc_dynamic id=7d\n"

            with patch.object(catalog, "ROOT", root), patch.object(catalog.subprocess, "check_output", side_effect=fake_aapt):
                with self.assertRaisesRegex(ValueError, "ADD_MODULE"):
                    catalog.generate_module(candidate, candidate / "DexAdvanced-base.apk", target, build,
                                            "poc_dynamic", signer, "aapt2", allow_add=False)
                catalog.generate_module(candidate, candidate / "DexAdvanced-base.apk", target, build,
                                        "poc_dynamic", signer, "aapt2", allow_add=True)
            catalog.publish_module(candidate, ota, build, "poc_dynamic", signer)
            dev_index = catalog.load_json(ota / "module-updates" / build / "dev-index.json")
            self.assertEqual("poc_dynamic", dev_index["modules"][0]["id"])
            self.assertEqual(["displaycontrol"], dev_index["modules"][0]["dependencies"])
            self.assertFalse((ota / "module-updates" / build / "index.json").exists())
            self.assertEqual(b"stable pointer", (ota / "latest.json").read_bytes())

            # Package ID collision with existing split must fail.
            with patch.object(catalog, "ROOT", root), patch.object(
                    catalog.subprocess, "check_output",
                    return_value="Package name=com.dexadvanced.app.collision id=7e\n"):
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
            catalog.write_json(published / "catalog.json", base)
            (root / "latest.json").write_bytes(b"stable latest untouched")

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
                catalog.publish_module(art, root, build, module_id, signer)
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
