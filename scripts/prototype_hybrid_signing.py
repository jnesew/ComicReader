#!/usr/bin/env python3
"""Exercise APK v3.2 with disposable keys. Never consumes release signing settings."""
import argparse
from contextlib import chdir
import hashlib
import json
import os
from pathlib import Path
import secrets
import shutil
import subprocess
import sys
import tempfile
import zipfile

from compare_apk_signatures import load_copier

SCRIPTS = Path(__file__).resolve().parent
PAYLOAD = b"Disposable signing fixture payload"


def run(*command, reject=None, env=None):
    result = subprocess.run(command, capture_output=True, stdin=subprocess.DEVNULL, env=env)
    if reject is None and result.returncode == 0:
        return result.stdout
    output = (result.stdout + result.stderr).decode(errors="replace")
    if reject and result.returncode > 0 and reject in output:
        return
    raise RuntimeError(f"{command[0]} returned {result.returncode}, expected "
                       f"{reject or 'success'}\n{output}")


def digest(path):
    return hashlib.sha256(Path(path).read_bytes()).hexdigest()


def fixture(sdk, tools, code):
    Path("AndroidManifest.xml").write_text(f"""
<manifest xmlns:android="http://schemas.android.com/apk/res/android"
    package="io.github.jnesew.hybridfixture" android:versionCode="{code}" android:versionName="1.0.0">
    <uses-sdk android:minSdkVersion="26" android:targetSdkVersion="36"/>
    <application android:hasCode="false" android:label="PComics Signing Test"/>
</manifest>""")
    run(tools / "aapt2", "link", "-I", sdk / "platforms/android-36/android.jar",
        "--manifest", "AndroidManifest.xml", "-o", "raw.apk")
    with zipfile.ZipFile("raw.apk", "a") as apk:
        # apksigcopier reads the final 1024 bytes even on tiny fixtures.
        apk.writestr(zipfile.ZipInfo("assets/payload.txt"), PAYLOAD.ljust(2048))
    unsigned = f"fixture-{code}.apk"
    run(tools / "zipalign", "-P", "16", "4", "raw.apk", unsigned)
    return unsigned


def keystore(alias):
    return ["--ks", alias + ".p12", "--ks-pass", "env:FIXTURE_SECRET", "--ks-key-alias", alias]


def generate_keys(env):
    certificates = {}
    for alias in ("base", "classical", "pqc", "unrelated"):
        algorithm = (["-keyalg", "ML-DSA-65", "-sigalg", "ML-DSA-65"] if alias == "pqc"
                     else ["-keyalg", "RSA", "-keysize", "4096"])
        store = ["-alias", alias, "-keystore", alias + ".p12", "-storetype", "PKCS12",
                 "-storepass:env", "FIXTURE_SECRET"]
        run("keytool", "-genkeypair", *store, *algorithm, "-validity", "1",
            "-dname", "CN=Disposable Test " + alias, env=env)
        certificates[alias] = run("keytool", "-exportcert", *store, env=env)
    return certificates


def experiment(sdk, reader):
    tools = sdk / "build-tools/35.0.1"
    signer = sdk / "build-tools/37.0.0/apksigner"
    jar = signer.parent / "lib/apksigner.jar"
    copier = load_copier()
    run("javac", "-proc:none", "--release", "17", "-cp", jar, "-d", ".",
        SCRIPTS / "HybridSigningProbe.java")
    if reader:
        subprocess.run([SCRIPTS / "verify-reproducible-build.sh", "--output", Path.cwd() / "reader.apk"],
                       check=True, stdout=sys.stderr)

    env = dict(os.environ, FIXTURE_SECRET=secrets.token_urlsafe(32))
    certs = generate_keys(env)
    pins = {name: hashlib.sha256(cert).hexdigest() for name, cert in certs.items()}
    probe = ["java", "-cp", "." + os.pathsep + str(jar), "HybridSigningProbe"]
    expected = [pins["base"], pins["classical"], pins["pqc"]]
    report = {"cert_sha256": pins, "fixtures": {}}

    def lineage(parent, role, rollback):
        path = f"{parent}-{role}-{rollback}.lin"
        if Path(path).exists():
            return path
        run(signer, "rotate", "--out", path, "--old-signer", *keystore(parent),
            "--set-rollback", rollback, "--new-signer", *keystore(role), env=env)
        return path

    def hybrid(rollback, pqc_parent="base"):
        args = ["--hybrid-min-sdk-version", "37", *keystore("base")]
        for role, parent in (("classical", "base"), ("pqc", pqc_parent)):
            args.extend(["--next-signer", *keystore(role), "--hybrid-signer-role", role,
                         "--signer-lineage", lineage(parent, role, rollback)])
        return args

    def sign(unsigned, output, config, reject=None):
        run(signer, "sign", "--out", output, "--alignment-preserved", "true",
            "--debuggable-apk-permitted", "false", "--v4-signing-enabled", "false",
            *config, unsigned, env=env, reject=reject)
        if reject is None:
            run(signer, "verify", output)
            run(tools / "zipalign", "-c", "-P", "16", "4", output)

    def compare(unsigned, signed, config, rollback):
        # Reuse the exact same keys AND lineage files on the second signing.
        sign(unsigned, "repeat.apk", config)
        for apk in (signed, "repeat.apk"):
            run(*probe, apk, *expected, rollback)
        copied = "copied-" + signed
        copier.do_copy(signed, unsigned, copied, copier.AUTO, exclude=copier.exclude_default)
        if digest(copied) != digest(signed):
            raise RuntimeError("Copying the original signing block changed the APK")
        run(*probe, copied, *expected, rollback)
        run(sys.executable, SCRIPTS / "compare_apk_signatures.py", "--apksigner", signer, signed, unsigned)
        return {"unsigned": digest(unsigned), "signed": digest(signed), "copied": digest(copied),
                "repeat": digest("repeat.apk"), "signed_repeats_identical": digest(signed) == digest("repeat.apk")}

    transition = hybrid("true")
    hardened = hybrid("false")
    for code, (name, config) in enumerate([
        ("legacy", keystore("base")), ("transition", transition), ("hardened", hardened),
        ("recovery", keystore("base")), ("unrelated", keystore("unrelated")),
    ], start=1):
        unsigned = fixture(sdk, tools, code)
        signed = name + ".apk"
        sign(unsigned, signed, config)
        report["fixtures"][signed] = {"code": code, "sha256": digest(signed)}
        if name == "transition":
            report["comparison"] = compare(unsigned, signed, config, "true")
        elif name == "hardened":
            run(*probe, signed, *expected, "false")

    run(*probe, "legacy.apk", *expected, "true", reject="Missing or unexpected scheme")
    run(*probe, "hardened.apk", *expected, "true", reject="Unexpected rotation capabilities")
    run(*probe, "transition.apk", expected[0], expected[2], expected[1], "true", reject="Wrong hybrid signer")
    sign(unsigned, "invalid.apk", hybrid("true", "unrelated"), reject="do not have the same signing history")

    original = Path("transition.apk").read_bytes()
    for target in (PAYLOAD, certs["pqc"]):
        damaged = bytearray(original)
        damaged[original.index(target) + len(target) - 1] ^= 1
        Path("damaged.apk").write_bytes(damaged)
        if target != PAYLOAD:
            # Even with an invalid hybrid block, legacy verification must still pass.
            run(signer, "verify", "--max-sdk-version", "36", "damaged.apk")
        run(signer, "verify", "--min-sdk-version", "37", "--max-sdk-version", "37",
            "damaged.apk", reject="DOES NOT VERIFY")
    report["negative_checks"] = ["legacy_only", "rollback", "swapped_pins", "wrong_parent",
                                 "altered_payload", "altered_pqc_certificate"]
    if reader:
        sign("reader.apk", "test-reader.apk", hardened)
        report["reader"] = compare("reader.apk", "test-reader.apk", hardened, "false")
    return report


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--reader", action="store_true", help="Also test two clean, offline reader builds.")
    parser.add_argument("--fixtures", type=Path, help="New directory for signed no-code test APKs and hashes.")
    args = parser.parse_args()
    output = args.fixtures.absolute() if args.fixtures else None
    if output and output.exists():
        parser.error("Choose a new fixture directory")
    sdk = Path(os.environ["ANDROID_HOME"]).resolve()
    if "JAVA_HOME" in os.environ:
        os.environ["PATH"] = str(Path(os.environ["JAVA_HOME"]).resolve() / "bin") + os.pathsep + os.environ["PATH"]
    with tempfile.TemporaryDirectory(prefix="pcomics-hybrid-") as work, chdir(work):
        report = experiment(sdk, args.reader)
        summary = json.dumps(report, indent=2)
        if output:
            output.mkdir(parents=True, mode=0o700)
            for name in report["fixtures"]:
                shutil.copyfile(name, output / name)
            (output / "report.json").write_text(summary + "\n")
        print(summary)


if __name__ == "__main__":
    main()
