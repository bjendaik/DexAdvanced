"""Run the Lab-only RC5/RC6 pointer recovery on a selected Android device."""

import argparse
import os
from pathlib import Path, PurePosixPath
import re
import subprocess
import tempfile
import uuid


PACKAGE = "com.dexadvanced.app.lab"
LAB_SIGNER = "e05acd07c08637da649f3f417e10c2d965a533104216230d2cc58adcd37de0d0"
HERE = Path(__file__).resolve().parent


def verify_target(dump, package_paths):
    versions = set(re.findall(r"^\s+versionCode=(\d+)\b", dump, flags=re.MULTILINE))
    if versions not in ({"28"}, {"29"}):
        raise ValueError("Expected installed Lab RC5/28 or RC6/29.")
    paths = [line.removeprefix("package:") for line in package_paths.splitlines()
             if line.startswith("package:/data/app/")]
    base = [path for path in paths if path.endswith("/base.apk")]
    if len(base) != 1 or str(PurePosixPath(base[0]).with_name("split_multimonitor.apk")) not in paths:
        raise ValueError("Expected Lab Base and the installed Multi Monitor split.")
    return base[0]


def verify_signer(certificates):
    signers = re.findall(r"^Signer #\d+ certificate SHA-256 digest: ([0-9a-f]+)\s*$",
                         certificates, flags=re.MULTILINE)
    if signers != [LAB_SIGNER]:
        raise ValueError("The installed Base does not have the fixed Lab signer.")


def run(*command, checked=True):
    result = subprocess.run([str(arg) for arg in command], capture_output=True, text=True, timeout=120)
    if checked and result.returncode:
        raise ValueError((result.stderr or result.stdout).strip() or f"{Path(command[0]).name} failed.")
    return result.stdout.strip()


def build_helper(sdk, jdk, directory):
    windows = os.name == "nt"
    java = jdk / "bin" / ("java.exe" if windows else "java")
    javac = jdk / "bin" / ("javac.exe" if windows else "javac")
    android = sdk / "platforms" / "android-36" / "android.jar"
    d8 = sdk / "build-tools" / "36.0.0" / "lib" / "d8.jar"
    source_dir = HERE.parent / "multimonitor/src/main/java/com/dexadvanced/multimonitor"
    sources = [source_dir / f"{name}.java" for name in
               ("MiracastPlatform", "WifiRadio", "PointerLayout", "PointerLayoutStore", "WirelessDisplaySetting")]
    classes = directory / "classes"
    classes.mkdir()
    run(javac, "--release", "17", "-classpath", android, "-d", classes,
        HERE / "MultiMonitorLegacyRecovery.java", *sources)
    dex = directory / "recovery.jar"
    run(java, "-cp", d8, "com.android.tools.r8.D8", "--min-api", "31", "--lib", android,
        "--output", dex, *sorted(classes.rglob("*.class")))
    return dex


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--serial", required=True, help="ADB device serial")
    parser.add_argument("--sdk", type=Path, required=True, help="Android SDK with platform 36 and build-tools 36.0.0")
    parser.add_argument("--jdk", type=Path, required=True, help="JDK 17 or newer")
    parser.add_argument("--apply", action="store_true", help="Perform verified pointer recovery; default is inspect only")
    args = parser.parse_args()
    windows = os.name == "nt"
    adb = args.sdk / "platform-tools" / ("adb.exe" if windows else "adb")
    java = args.jdk / "bin" / ("java.exe" if windows else "java")
    apksigner = args.sdk / "build-tools/36.0.0/lib/apksigner.jar"
    device = (adb, "-s", args.serial)
    remote = f"/data/local/tmp/lab-mm-recovery-{uuid.uuid4().hex}.jar"
    try:
        if run(*device, "shell", "id", "-u") != "2000" or run(*device, "shell", "am", "get-current-user") != "0":
            raise ValueError("Expected a non-root ADB shell and Android user 0.")
        def installed_base():
            return verify_target(run(*device, "shell", "dumpsys", "package", PACKAGE),
                                 run(*device, "shell", "pm", "path", "--user", "0", PACKAGE))

        with tempfile.TemporaryDirectory(prefix="lab-multimonitor-") as temporary:
            directory = Path(temporary)
            installed = installed_base()
            base = directory / "base.apk"
            run(*device, "pull", installed, base)
            verify_signer(run(java, "-jar", apksigner, "verify", "--print-certs", base))
            dex = build_helper(args.sdk, args.jdk, directory)
            if installed_base() != installed:
                raise ValueError("Lab changed during preflight; start again.")
            try:
                run(*device, "push", dex, remote)
                run(*device, "shell", "chmod", "444", remote)
                print(run(*device, "shell", f"CLASSPATH={remote}", "app_process", "/system/bin",
                          "com.dexadvanced.multimonitor.MultiMonitorLegacyRecovery",
                          "apply" if args.apply else "inspect"))
            finally:
                run(*device, "shell", "rm", "-f", remote, checked=False)
    except (OSError, ValueError, subprocess.TimeoutExpired) as error:
        parser.exit(1, f"Multi Monitor recovery stopped: {error}\n")


if __name__ == "__main__":
    main()
