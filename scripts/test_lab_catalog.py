import importlib.util
import os
import pathlib
import subprocess
import sys
import tempfile
import unittest


spec = importlib.util.spec_from_file_location("lab_catalog", pathlib.Path(__file__).with_name("lab-catalog.py"))
catalog = importlib.util.module_from_spec(spec)
spec.loader.exec_module(catalog)


class PublishTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = pathlib.Path(self.temp.name)
        self.target = self.root / "published"
        self.source = self.root / "apk"
        self.source.mkdir()
        self.signer = "a" * 64
        names = ["base", *catalog.version()["moduleIds"].split(","), "spen"]
        for name in names:
            (self.source / f"DexAdvanced-{name}.apk").write_bytes(name.encode())

    def publish(self, code, attempt, mode, signer, pin, spen_version=None, channel=None):
        build = f"{'1' * 40}-1-{attempt}"
        catalog.generate(self.source, build, signer, mode)
        data = catalog.load_json(self.source / "catalog.json")
        data["hostVersionCode"] = code
        if spen_version is not None:
            next(module for module in data["modules"] if module["id"] == "spen")["version"] = spen_version
        catalog.write_json(self.source / "catalog.json", data)
        args = [sys.executable, spec.origin, "publish", self.source, self.target, build]
        if channel:
            args += ["--channel", channel]
        return build, subprocess.run(
            args,
            env={**os.environ, "LAB_SIGNER_SHA256": pin}, capture_output=True, text=True,
        )

    def test_temporary_build_cannot_advance_pointer(self):
        _, result = self.publish(26, 1, "temporary", self.signer, "")
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertFalse((self.target / "latest.json").exists())

    def test_unpinned_persistent_build_is_rejected_before_publication(self):
        _, result = self.publish(26, 1, "persistent", self.signer, "b" * 64)
        self.assertNotEqual(0, result.returncode)
        self.assertFalse(self.target.exists())

    def test_persistent_pointer_advances_only_with_increasing_version(self):
        first, first_result = self.publish(26, 1, "persistent", self.signer, self.signer)
        _, retry = self.publish(26, 2, "persistent", self.signer, self.signer)
        _, old = self.publish(25, 3, "persistent", self.signer, self.signer)
        for result in (first_result, retry, old):
            self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual(first, catalog.load_json(self.target / "latest.json")["buildId"])
        second, result = self.publish(27, 4, "persistent", self.signer, self.signer)
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual(second, catalog.load_json(self.target / "latest.json")["buildId"])

    def test_higher_host_code_cannot_advertise_an_older_split_to_rc4(self):
        first, result = self.publish(26, 1, "persistent", self.signer, self.signer, "1.0.0-rc10")
        self.assertEqual(0, result.returncode, result.stderr)
        rejected, result = self.publish(27, 2, "persistent", self.signer, self.signer, "1.0.0-rc9")
        self.assertNotEqual(0, result.returncode)
        self.assertIn("spen", result.stderr)
        self.assertEqual(first, catalog.load_json(self.target / "latest.json")["buildId"])
        self.assertFalse((self.target / "catalog" / rejected).exists())

    def test_advances_for_equal_split_precedence_and_then_stable(self):
        _, result = self.publish(26, 1, "persistent", self.signer, self.signer, "1.0.0-rc4")
        self.assertEqual(0, result.returncode, result.stderr)
        equal, result = self.publish(27, 2, "persistent", self.signer, self.signer, "1.0.0-rc.4+rebuild")
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual(equal, catalog.load_json(self.target / "latest.json")["buildId"])
        stable, result = self.publish(28, 3, "persistent", self.signer, self.signer, "1.0.0")
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual(stable, catalog.load_json(self.target / "latest.json")["buildId"])

    def test_catalog_only_is_available_to_its_host_without_an_ota_pointer(self):
        build, result = self.publish(31, 1, "persistent", self.signer, self.signer, channel="catalog-only")
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual(build, catalog.load_json(self.target / "catalog" / build / "catalog.json")["buildId"])
        self.assertFalse((self.target / "latest.json").exists())
        self.assertFalse((self.target / "acceptance.json").exists())

    def test_acceptance_pointer_is_independent_and_cannot_downgrade_public_modules(self):
        public, result = self.publish(30, 1, "persistent", self.signer, self.signer, "1.0.0-rc10")
        self.assertEqual(0, result.returncode, result.stderr)
        _, rejected = self.publish(31, 2, "persistent", self.signer, self.signer, "1.0.0-rc9", "acceptance")
        self.assertNotEqual(0, rejected.returncode)
        self.assertIn("logical module version downgrade", rejected.stderr)
        self.assertFalse((self.target / "acceptance.json").exists())
        build, result = self.publish(31, 3, "persistent", self.signer, self.signer, "1.0.0", "acceptance")
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual(public, catalog.load_json(self.target / "latest.json")["buildId"])
        self.assertEqual(build, catalog.load_json(self.target / "acceptance.json")["buildId"])

    def test_existing_immutable_catalog_can_move_to_acceptance_without_overwrite(self):
        build, result = self.publish(31, 1, "persistent", self.signer, self.signer, channel="catalog-only")
        self.assertEqual(0, result.returncode, result.stderr)
        published = self.target / "catalog" / build / "catalog.json"
        before = published.read_bytes()
        _, result = self.publish(31, 1, "persistent", self.signer, self.signer, "1.0.1", "acceptance")
        self.assertNotEqual(0, result.returncode)
        self.assertEqual(before, published.read_bytes())
        self.assertFalse((self.target / "acceptance.json").exists())
        _, result = self.publish(31, 1, "persistent", self.signer, self.signer, channel="acceptance")
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual(before, published.read_bytes())
        self.assertEqual(build, catalog.load_json(self.target / "acceptance.json")["buildId"])


if __name__ == "__main__":
    unittest.main()
