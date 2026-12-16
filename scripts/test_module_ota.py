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
            catalog.verify_base_payload(before, after)
            with zipfile.ZipFile(after, "w") as apk:
                apk.writestr("classes.dex", b"incompatible")
            with self.assertRaisesRegex(ValueError, "classes.dex"):
                catalog.verify_base_payload(before, after)
