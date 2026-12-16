import importlib.util
import pathlib
import tempfile
import unittest
import zipfile

spec = importlib.util.spec_from_file_location("lab_catalog", pathlib.Path(__file__).with_name("lab-catalog.py"))
catalog = importlib.util.module_from_spec(spec)
spec.loader.exec_module(catalog)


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
                        base={"sha256": "d" * 64}, modules=[original_camera, original_display])
            catalog.write_json(published / "catalog.json", base)
            original_catalog = (published / "catalog.json").read_bytes()
            (root / "latest.json").write_bytes(b"original latest pointer")
            artifact = root / "artifact"
            artifact.mkdir()
            for old, version in ((original_camera, "0.1.0-dev.3"), (original_display, "1.0.1")):
                module_id = old["id"]
                apk = f"DexAdvanced-{module_id}.apk"
                (artifact / apk).write_bytes(version.encode())
                candidate = {**old, "version": version, **catalog.apk_metadata(artifact, apk)}
                catalog.write_json(artifact / "index.json", catalog.module_index(base, [candidate]))
                catalog.publish_module(artifact, root, build, module_id, signer)
                self.assertEqual(version.encode(), (root / "module-updates" / build / candidate["sha256"] / apk).read_bytes())
            index = catalog.load_json(root / "module-updates" / build / "index.json")
            self.assertEqual({"camera": "0.1.0-dev.3", "displaycontrol": "1.0.1"},
                             {module["id"]: module["version"] for module in index["modules"]})
            self.assertEqual(original_catalog, (published / "catalog.json").read_bytes())
            self.assertEqual(b"original latest pointer", (root / "latest.json").read_bytes())
