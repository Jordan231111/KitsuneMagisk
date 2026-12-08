import base64
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import patch

from tools import hosted_publisher as publisher


@unittest.skipUnless(shutil.which("keytool") and shutil.which("openssl"), "Requires JDK and OpenSSL")
class HostedPublisherTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.scratch = tempfile.TemporaryDirectory()
        cls.addClassCleanup(cls.scratch.cleanup)
        working = Path(cls.scratch.name)
        cls.root = working / "publisher"
        cls.root.mkdir()
        (cls.root / "updates").mkdir()
        (cls.root / "tools").mkdir()
        for script in (publisher.ROOT / "tools").glob("*.py"):
            shutil.copyfile(script, cls.root / "tools" / script.name)
        key = working / "fixture.p12"
        cls.password = "disposable-publisher-fixture"
        env = dict(os.environ, FIXTURE_PASSWORD=cls.password)
        keytool = ["keytool", "-storetype", "PKCS12", "-keystore", str(key), "-storepass:env", "FIXTURE_PASSWORD",
                   "-alias", "fixture"]
        subprocess.run([*keytool, "-genkeypair", "-noprompt", "-keyalg", "RSA", "-keysize", "2048",
                        "-dname", "CN=Disposable publisher fixture"], check=True, env=env, capture_output=True)
        cls.certificate = subprocess.check_output([*keytool, "-exportcert"], env=env)
        cls.pin = hashlib.sha256(cls.certificate).hexdigest()
        cls.keystore = base64.b64encode(key.read_bytes()).decode()
        other = working / "other.p12"
        subprocess.run(["keytool", "-genkeypair", "-storetype", "PKCS12", "-keystore", str(other),
                        "-storepass:env", "FIXTURE_PASSWORD", "-alias", "fixture", "-keyalg", "RSA",
                        "-keysize", "2048", "-dname", "CN=Other disposable key"], check=True,
                       env=env, capture_output=True)
        cls.other_keystore = base64.b64encode(other.read_bytes()).decode()
        cls.remote = f"https://github.com/{publisher.REPOSITORY}.git"
        (cls.root / "updates/trust.json").write_text(json.dumps({
            "repository": publisher.REPOSITORY, "certificate": base64.b64encode(cls.certificate).decode(),
            "certificate_sha256": cls.pin,
            "application_id": "test.publisher", "default_channel": "stable", "schema": 1,
            "metadata_base": f"https://raw.githubusercontent.com/{publisher.REPOSITORY}/update-feed/v1/test.publisher/{cls.pin}/",
        }))
        def git(*args):
            return subprocess.check_output(["git", "-C", str(cls.root), *args], text=True, stderr=subprocess.PIPE)
        git("init", "-q")
        git("add", "updates/trust.json", "tools")
        git("-c", "user.name=fixture", "-c", "user.email=fixture@example.invalid", "commit", "-qm", "fixture")
        cls.sha = git("rev-parse", "HEAD").strip()

    def setUp(self):
        temp = tempfile.TemporaryDirectory(dir=self.scratch.name)
        self.addCleanup(temp.cleanup)
        self.temp = Path(temp.name).resolve()
        self.event = self.temp / "event.json"
        self.event.write_text(json.dumps({"inputs": {"operation": "challenge"}}))
        self.env = {
            "PATH": os.environ["PATH"], "RUNNER_TEMP": str(self.temp),
            "GITHUB_EVENT_PATH": str(self.event), "GITHUB_EVENT_NAME": "workflow_dispatch",
            "GITHUB_REPOSITORY": publisher.REPOSITORY, "GITHUB_REF": publisher.TAG_REF,
            "GITHUB_REF_PROTECTED": "true", "GITHUB_SHA": self.sha,
            "GITHUB_WORKFLOW_REF": f"{publisher.REPOSITORY}/.github/workflows/feed-publisher.yml@{publisher.TAG_REF}",
            "GITHUB_RUN_ID": "123", "GITHUB_RUN_ATTEMPT": "2", "PUBLISHER_KEYSTORE_B64": self.keystore,
            "PUBLISHER_KEYSTORE_PASSWORD": self.password, "PUBLISHER_KEY_ALIAS": "fixture",
        }
        self.private = self.temp / "kitsune-publisher-private"
        self.proof = self.temp / "kitsune-recovery-proof"

    def run_publisher(self, action, **environment):
        with patch.dict(os.environ, self.env | environment, clear=True):
            publisher.run(action, self.root)

    def test_dispatch_and_tag_creation_sign_fresh_public_challenges(self):
        nonces = set()
        for event in ("workflow_dispatch", "push"):
            if event == "push":
                self.event.write_text(json.dumps({"created": True, "deleted": False}))
            self.run_publisher("challenge", GITHUB_EVENT_NAME=event)
            self.assertFalse(self.private.exists())
            self.assertEqual({p.name for p in self.proof.iterdir()}, {"recovery.csr", "certificate.der"})
            self.assertEqual(self.certificate, (self.proof / "certificate.der").read_bytes())
            request = str(self.proof / "recovery.csr")
            result = subprocess.run(["openssl", "req", "-in", request, "-verify", "-noout", "-subject",
                                     "-nameopt", "RFC2253"], check=True, capture_output=True, text=True)
            subject = result.stdout
            self.assertIn("OU=KitsuneMagisk publisher recovery v1", subject)
            self.assertIn(f"OU=commit {self.sha}", subject)
            self.assertIn("OU=GitHub run 123 attempt 2", subject)
            self.assertIn(f"O={publisher.REPOSITORY}", subject)
            nonces.add(re.search(r"CN=([a-f0-9]{64})(?:,|$)", subject.strip())[1])
            shutil.rmtree(self.proof)
        self.assertEqual(2, len(nonces))

    def test_wrong_reference_repository_workflow_or_operation_cannot_load_credentials(self):
        cases = [
            ("challenge", {"GITHUB_REF": "refs/heads/kitsune-feed-publisher-v2"}),
            ("challenge", {"GITHUB_REPOSITORY": "fork/KitsuneMagisk"}),
            ("challenge", {"GITHUB_WORKFLOW_REF": f"{publisher.REPOSITORY}/.github/workflows/other.yml@{publisher.TAG_REF}"}),
            ("challenge", {"GITHUB_REF_PROTECTED": "false"}),
            ("challenge", {"GITHUB_EVENT_NAME": "pull_request_target"}),
            ("challenge", {"GITHUB_EVENT_NAME": "schedule"}),
            ("challenge", {"GITHUB_SHA": "0" * 40}), ("renew", {}),
        ]
        with patch.object(publisher, "write_profile") as load:
            for action, changes in cases:
                with self.subTest(action=action, changes=changes), self.assertRaises(ValueError):
                    self.run_publisher(action, **changes)
            for created, deleted, action in ((True, False, "renew"), (False, False, "challenge"), (False, True, "challenge")):
                self.event.write_text(json.dumps({"created": created, "deleted": deleted}))
                with self.subTest(created=created, deleted=deleted, action=action), self.assertRaises(ValueError):
                    self.run_publisher(action, GITHUB_EVENT_NAME="push")
            load.assert_not_called()
        self.assertFalse(self.proof.exists())
        self.assertFalse(self.private.exists())

    def test_private_files_and_key_environment_are_removed_even_on_failure(self):
        self.event.write_text(json.dumps({"inputs": {"operation": "renew"}}))
        def check(profile, private, root):
            self.assertEqual(self.root, root)
            self.assertEqual(self.private, private)
            self.assertEqual(0, private.stat().st_mode & 0o077)
            for path in private.iterdir():
                self.assertEqual(0, path.stat().st_mode & 0o077)
            self.assertTrue(profile.is_file())
            for name in ("PUBLISHER_KEYSTORE_B64", "PUBLISHER_KEYSTORE_PASSWORD", "PUBLISHER_KEY_ALIAS"):
                self.assertNotIn(name, os.environ)
            raise ValueError("simulated verification failure")
        with patch.object(publisher, "renew", side_effect=check) as publish, self.assertRaisesRegex(ValueError, "simulated"):
            self.run_publisher("renew")
        publish.assert_called_once()
        self.assertFalse(self.private.exists())
        self.assertFalse(self.proof.exists())

    def test_wrong_signer_password_and_anchor_refused_without_publishing(self):
        for env in ({"PUBLISHER_KEYSTORE_PASSWORD": "incorrect"}, {"PUBLISHER_KEY_ALIAS": "another"},
                    {"PUBLISHER_KEYSTORE_B64": "bad!"}, {"PUBLISHER_KEYSTORE_B64": self.other_keystore}):
            with self.subTest(keys=list(env)), self.assertRaises(ValueError):
                self.run_publisher("challenge", **env)
            self.assertFalse(self.private.exists())
            self.assertFalse(self.proof.exists())
        self.event.write_text(json.dumps({"inputs": {"operation": "renew"}}))
        with self.assertRaisesRegex(ValueError, "PUBLISHER_FEED_ANCHOR"):
            self.run_publisher("renew")
        self.assertFalse(self.private.exists())

    def test_real_renewal_cli_cannot_create_initial_publication(self):
        remote = self.temp / "remote.git"
        subprocess.run(["git", "clone", "--quiet", "--bare", str(self.root), str(remote)], check=True)
        subprocess.run(["git", "-C", str(remote), "update-ref", "refs/heads/update-feed", self.sha], check=True)
        self.event.write_text(json.dumps({"inputs": {"operation": "renew"}}))
        env = self.env | {
            "GIT_CONFIG_COUNT": "1", "GIT_CONFIG_KEY_0": f"url.{remote.as_uri()}.insteadOf",
            "GIT_CONFIG_VALUE_0": self.remote, "PUBLISHER_FEED_ANCHOR": self.sha, "GIT_TERMINAL_PROMPT": "0",
        }
        result = subprocess.run([sys.executable, str(self.root / "tools/hosted_publisher.py"), "renew"], env=env,
                                capture_output=True, text=True, timeout=30)
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("No published channel in the current signer namespace", result.stderr)
        self.assertEqual(subprocess.check_output(["git", "-C", str(remote), "rev-parse", "refs/heads/update-feed"],
                                                text=True).strip(), self.sha)
        self.assertFalse(self.private.exists())


if __name__ == "__main__":
    unittest.main()
