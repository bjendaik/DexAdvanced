import importlib.util
from pathlib import Path
from unittest import TestCase


def recovery_tool():
    script = Path(__file__).with_name("multimonitor-recovery.py")
    if not script.is_file():
        raise AssertionError("Legacy recovery has no entry point before RC7 is installed")
    spec = importlib.util.spec_from_file_location("multimonitor_recovery", script)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


class LegacyRecoveryTest(TestCase):
    def test_allows_only_rc5_and_rc6_with_the_multimonitor_split(self):
        tool = recovery_tool()
        paths = ("package:/data/app/lab/base.apk\n"
                 "package:/data/app/lab/split_multimonitor.apk\n")
        for version in (28, 29):
            with self.subTest(version=version):
                self.assertEqual(tool.verify_target(f"  versionCode={version} minSdk=31\n", paths),
                                 "/data/app/lab/base.apk")
        with self.assertRaisesRegex(ValueError, "28.*29"):
            tool.verify_target("  versionCode=30 minSdk=31\n", paths)
        with self.assertRaisesRegex(ValueError, "Multi Monitor"):
            tool.verify_target("  versionCode=29 minSdk=31\n", paths.splitlines()[0])

    def test_fixed_lab_signer_required(self):
        tool = recovery_tool()
        lab = "e05acd07c08637da649f3f417e10c2d965a533104216230d2cc58adcd37de0d0"
        tool.verify_signer(f"Signer #1 certificate SHA-256 digest: {lab}\n")
        with self.assertRaisesRegex(ValueError, "signer"):
            tool.verify_signer(f"Signer #1 certificate SHA-256 digest: {'0' * 64}\n")
        with self.assertRaisesRegex(ValueError, "signer"):
            tool.verify_signer(f"Signer #1 certificate SHA-256 digest: {lab}\n"
                               f"Signer #2 certificate SHA-256 digest: {'0' * 64}\n")
