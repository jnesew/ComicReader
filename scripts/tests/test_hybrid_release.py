"""Exercise the actual release signer and verifier with three disposable PKCS12 stores."""
from argparse import Namespace
from contextlib import chdir
import hashlib
import json
import os
from pathlib import Path
import secrets
import shutil
import sys
import tempfile
import unittest

SCRIPTS = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(SCRIPTS))
import prepare_obtainium_release as release
from prototype_hybrid_signing import fixture, run

SDK = Path(os.environ.get("ANDROID_HOME") or os.environ.get("ANDROID_SDK_ROOT") or "/missing-sdk")
TOOLS = SDK / "build-tools" / release.BUILD_TOOLS
SIGNER = TOOLS.parent / release.HYBRID_TOOLS / "apksigner"
REQUIRED = os.environ.get("COMICVIEWER_REQUIRE_SIGNING_TESTS") == "1"


@unittest.skipUnless(REQUIRED or SIGNER.is_file(), "Build Tools 37.0.0 required")
class HybridReleaseTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        temp = tempfile.TemporaryDirectory(prefix="hybrid release ")
        cls.addClassCleanup(temp.cleanup)
        cls.root = Path(temp.name)
        cls.env = {k: v for k, v in os.environ.items() if k not in release.SIGNING_ENV
                   and k != "COMICVIEWER_EXPECTED_CERT_SHA256"}
        java = Path(cls.env.get("JAVA_HOME") or Path(shutil.which("java")).resolve().parents[1])
        cls.env.update(ANDROID_HOME=str(SDK), JAVA_HOME=str(java),
                       PATH=str(java / "bin") + os.pathsep + cls.env["PATH"],
                       COMICVIEWER_HYBRID_DIR=str(cls.root),
                       COMICVIEWER_KEYSTORE_PATH=str(cls.root / "base.p12"),
                       COMICVIEWER_KEY_ALIAS="pcomics-base")
        (cls.root / "scripts").mkdir()
        for name in ("HybridSigningProbe.java", "SigningKeyProbe.java", "compare_apk_signatures.py"):
            shutil.copyfile(SCRIPTS / name, cls.root / "scripts" / name)
        (cls.root / "gradle.properties").write_text("comicViewerHybridFromCode=14\n")
        cls.passwords = {}
        pins = {}
        with chdir(cls.root):
            cls.unsigned = cls.root / fixture(SDK, TOOLS, 14)
            for role, name in (("base", "STORE"), ("classical", "CLASSICAL"), ("pqc", "PQC")):
                secret = secrets.token_urlsafe(24)
                cls.passwords[f"COMICVIEWER_{name}_PASSWORD"] = secret
                env = dict(cls.env, TEMP_SECRET=secret)
                store = ["-storetype", "PKCS12", "-alias", f"pcomics-{role}", "-keystore", role + ".p12",
                         "-storepass:env", "TEMP_SECRET"]
                algorithm = ["-keyalg", "ML-DSA-65", "-sigalg", "ML-DSA-65"] if role == "pqc" else ["-keyalg", "RSA", "-keysize", "4096"]
                run("keytool", "-genkeypair", *store, *algorithm, "-validity", "1",
                    "-dname", "CN=Disposable " + role, env=env)
                cert = run("keytool", "-exportcert", *store, env=env)
                pins[role] = hashlib.sha256(cert).hexdigest()
                if role != "base":
                    env["TEMP_BASE"] = cls.passwords["COMICVIEWER_STORE_PASSWORD"]
                    run(SIGNER, "rotate", "--out", role + ".lineage", "--old-signer", "--ks", "base.p12",
                        "--ks-pass", "env:TEMP_BASE", "--set-installed-data", "true", "--set-rollback", "true",
                        "--new-signer", "--ks", role + ".p12", "--ks-pass", "env:TEMP_SECRET", env=env)
        cls.base = pins.pop("base")
        (cls.root / release.CERTIFICATE_PIN).write_text(cls.base)
        (cls.root / "scripts/release-hybrid.json").write_text(json.dumps(dict(pins, remove_rollback_from_code=None)))
        cls.policy = release.hybrid_policy(cls.root, 14, cls.base)
        cls.args = Namespace(non_interactive=True, setup=False)

    def inputs(self, passwords):
        return release.signing_inputs(self.root, self.env, self.args, passwords, self.base, self.policy)

    def test_reject_legacy_only_and_preserve_history_across_rollback_cutover(self):
        signed = self.root / "legacy.apk"
        password = self.passwords["COMICVIEWER_STORE_PASSWORD"]
        release.sign_apk(self.root, TOOLS, self.env,
                         [(self.root / "base.p12", "pcomics-base", password, password)], self.unsigned, signed)
        with self.assertRaises(release.ReleaseError):
            release.verify_apk(self.root, TOOLS, self.env, signed, self.unsigned, self.base)
        path = self.root / "scripts/release-hybrid.json"
        original = path.read_text()
        self.addCleanup(path.write_text, original)
        policy = json.loads(original)
        path.write_text(json.dumps(dict(policy, remove_rollback_from_code=15)))
        self.assertTrue(release.hybrid_policy(self.root, 14, self.base)["rollback"])
        self.assertFalse(release.hybrid_policy(self.root, 15, self.base)["rollback"])
        path.write_text(json.dumps(dict(policy, pqc=policy["classical"])))
        with self.assertRaises(release.ReleaseError):
            release.hybrid_policy(self.root, 14, self.base)
        path.unlink()
        with self.assertRaises(release.ReleaseError):
            release.hybrid_policy(self.root, 14, self.base)

    def test_sign_with_distinct_passwords_and_verify_exact_rebuild(self):
        signed = self.root / "hybrid.apk"
        release.sign_apk(self.root, TOOLS, self.env, self.inputs(self.passwords), self.unsigned, signed)
        release.verify_apk(self.root, TOOLS, self.env, signed, self.unsigned, self.base)
        with self.assertRaises(release.ReleaseError):
            release.hybrid_probe(self.root, self.env, signed, dict(self.policy, rollback=False))
        with self.assertRaises(release.ReleaseError):
            release.hybrid_probe(self.root, self.env, signed, dict(self.policy, pqc=self.policy["classical"],
                                                                  classical=self.policy["pqc"]))

    def test_reject_swapped_proofs_and_wrong_password(self):
        self.assertIsNone(release.hybrid_policy(self.root, 13, self.base))
        with self.assertRaises(release.ReleaseError):
            self.inputs(dict(self.passwords, COMICVIEWER_CLASSICAL_PASSWORD="incorrect"))
        with self.assertRaises(release.ReleaseError):
            release.hybrid_probe(self.root, self.env, self.root,
                                 dict(self.policy, pqc=self.policy["classical"], classical=self.policy["pqc"]))
