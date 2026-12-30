import importlib.util
import json
import os
import pathlib
import subprocess
import sys
import tempfile
import unittest
import zipfile


spec = importlib.util.spec_from_file_location("lab_catalog", pathlib.Path(__file__).with_name("lab-catalog.py"))
catalog = importlib.util.module_from_spec(spec)
spec.loader.exec_module(catalog)

NOTES_ASSET = "assets/dexadvanced/base-release-notes.json"


class PublishTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = pathlib.Path(self.temp.name)
        self.target = self.root / "published"
        self.source = self.root / "apk"
        self.source.mkdir()
        self.signer = "a" * 64
        names = [*catalog.version()["moduleIds"].split(","), "spen"]
        for name in names:
            (self.source / f"DexAdvanced-{name}.apk").write_bytes(name.encode())
        self.write_base()

    def write_base(self, notes=None):
        with zipfile.ZipFile(self.source / "DexAdvanced-base.apk", "w") as apk:
            apk.writestr("classes.dex", "original Base")
            if notes is not None:
                apk.writestr(NOTES_ASSET, json.dumps(notes, ensure_ascii=False))

    def base_notes(self):
        return {
            "version": catalog.version()["hostVersionName"],
            "releaseDate": "2026-12-17",
            "translations": {
                "en": {"features": ["Show release notes."], "fixes": [], "improvements": []},
                "vi": {"features": ["Xem ghi chú phát hành."], "fixes": [], "improvements": []},
                "en-GB": {"improvements": ["Browse the changelog."]},
            },
        }

    def publish(self, code, attempt, mode, signer, pin, spen_version=None, channel=None):
        build = f"{'1' * 40}-1-{attempt}"
        catalog.generate(self.source, build, signer, mode)
        data = catalog.load_json(self.source / "catalog.json")
        data["hostVersionCode"] = code
        if spen_version is not None:
            spen_module = next(module for module in data["modules"] if module["id"] == "spen")
            spen_module["version"] = spen_version
            if "releaseNotes" in spen_module:
                spen_module["releaseNotes"]["version"] = spen_version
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
        _, result = self.publish(31, 1, "persistent", self.signer, self.signer, "9.9.9", "acceptance")
        self.assertNotEqual(0, result.returncode)
        self.assertEqual(before, published.read_bytes())
        self.assertFalse((self.target / "acceptance.json").exists())
        _, result = self.publish(31, 1, "persistent", self.signer, self.signer, channel="acceptance")
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual(before, published.read_bytes())
        self.assertEqual(build, catalog.load_json(self.target / "acceptance.json")["buildId"])

    def test_base_catalog_and_both_pointers_share_the_bundled_notes(self):
        notes = self.base_notes()
        self.write_base(notes)
        build, result = self.publish(109, 1, "persistent", self.signer, self.signer, channel="acceptance")
        self.assertEqual(0, result.returncode, result.stderr)
        accepted = self.target / "catalog" / build
        published = accepted / "catalog.json"
        before = published.read_bytes()
        catalog.publish(accepted, self.target, build, self.signer)
        for path in (published, self.target / "acceptance.json", self.target / "latest.json"):
            self.assertEqual(notes, catalog.load_json(path)["releaseNotes"])
        self.assertEqual(before, published.read_bytes())

    def test_catalog_without_bundled_notes_can_still_be_promoted(self):
        build, result = self.publish(108, 1, "persistent", self.signer, self.signer, channel="catalog-only")
        self.assertEqual(0, result.returncode, result.stderr)
        source = self.target / "catalog" / build
        catalog.publish(source, self.target, build, self.signer)
        for path in (source / "catalog.json", self.target / "latest.json"):
            self.assertNotIn("releaseNotes", catalog.load_json(path))

    def test_generation_rejects_invalid_bundled_notes(self):
        notes = self.base_notes()
        invalid = (
            ("version", {**notes, "version": "0.0.1"}),
            ("date", {**notes, "releaseDate": "2026-02-31"}),
            ("date format", {**notes, "releaseDate": "20261217"}),
            ("missing English", {**notes, "translations": {"vi": notes["translations"]["vi"]}}),
            ("invalid locale tag", {**notes, "translations": {
                "en": notes["translations"]["en"], "en-a": notes["translations"]["vi"],
            }}),
            ("bullet type", {**notes, "translations": {"en": {"fixes": "Use an array."}}}),
            ("bullet length", {**notes, "translations": {"en": {"fixes": ["x" * 2048]}}}),
            ("bullet count", {**notes, "translations": {"en": {"fixes": ["x"] * 100}}}),
            ("UTF-8 object size", {**notes, "translations": {"en": {"fixes": ["ệ" * 490] * 9}}}),
        )
        for reason, candidate in invalid:
            with self.subTest(reason=reason):
                path = self.source / "catalog.json"
                path.unlink(missing_ok=True)
                self.write_base(candidate)
                with self.assertRaisesRegex(ValueError, "releaseNotes"):
                    catalog.generate(self.source, f"{'1' * 40}-1-1", self.signer, "persistent")
                self.assertFalse(path.exists())

    def test_publication_rejects_metadata_larger_than_the_android_catalog_limit(self):
        build = f"{'1' * 40}-1-1"
        catalog.generate(self.source, build, self.signer, "persistent")
        with (self.source / "catalog.json").open("ab") as file:
            file.write(b" " * 65536)
        with self.assertRaisesRegex(ValueError, "65536"):
            catalog.publish(self.source, self.target, build, self.signer)
        self.assertFalse(self.target.exists())

    def test_publication_rejects_notes_that_differ_from_the_bundled_asset(self):
        notes = self.base_notes()
        self.write_base(notes)
        build = f"{'1' * 40}-1-1"
        catalog.generate(self.source, build, self.signer, "persistent")
        path = self.source / "catalog.json"
        data = catalog.load_json(path)
        data["releaseNotes"]["translations"]["en"]["features"] = ["Different notes."]
        catalog.write_json(path, data)
        with self.assertRaisesRegex(ValueError, "releaseNotes"):
            catalog.publish(self.source, self.target, build, self.signer)
        self.assertFalse(self.target.exists())

    def test_release_body_uses_validated_catalog_notes_and_is_empty_for_old_catalogs(self):
        build = f"{'1' * 40}-1-1"
        output = self.root / "release.md"
        for notes in (self.base_notes(), None):
            with self.subTest(with_notes=notes is not None):
                self.write_base(notes)
                catalog.generate(self.source, build, self.signer, "persistent")
                subprocess.run(
                    [sys.executable, spec.origin, "render-release-notes", self.source / "catalog.json", output],
                    check=True,
                )
                body = output.read_text(encoding="utf-8")
                if notes is None:
                    self.assertEqual("", body)
                else:
                    self.assertIn("Release date: 2026-12-17", body)
                    self.assertIn("## Features", body)
                    self.assertIn("- Show release notes.", body)
                    self.assertNotIn("Tiếng Việt", body)
                    self.assertNotIn("Xem ghi chú phát hành.", body)
                    self.assertNotIn("Browse the changelog.", body)
                    self.assertNotIn("## Fixes", body)
                    self.assertEqual(notes, catalog.load_json(self.source / "catalog.json")["releaseNotes"])
                    self.assertEqual(notes, catalog.bundled_release_notes(
                        self.source / "DexAdvanced-base.apk", notes["version"]
                    )["releaseNotes"])


if __name__ == "__main__":
    unittest.main()
