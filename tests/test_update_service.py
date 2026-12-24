import base64
from contextlib import ExitStack
from datetime import datetime, timezone
import copy
import hashlib
import io
import json
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
from types import SimpleNamespace
import unittest
from unittest import mock
import urllib.request

from tools import renew_updates as renewal
from tools import update_service as update


def fixture():
    trust = {"repository": "Jordan231111/KitsuneMagisk", "application_id": "io.github.jordan231111.magisk",
             "certificate_sha256": "a" * 64}
    data = {
        "schema": 1, "channel": "beta", "build_channel": "next-system-experimental", "sequence": 2, "issued_at": 1000, "expires_at": 2000,
        "application_id": trust["application_id"], "product_version": "0.1.0-beta.1", "app_version_code": 31002,
        "version_name": "0.1.0-beta.1-kitsune.12345678", "source_commit": "1" * 40, "source_digest": "2" * 64,
        "source_dirty": False, "upstream_version": "31.0", "upstream_commit": "3" * 40,
        "build_id": "4" * 64, "protocol_version": 1, "variant": "release", "certificate_sha256": "a" * 64,
        "release_notes": "Verified test release", "tag": "kitsune-v0.1.0-beta.1", "min_sdk": 23,
    }
    for name, size in [("manager", 1024), ("stub", 256)]:
        data[name] = {"url": f'https://github.com/{trust["repository"]}/releases/download/{data["tag"]}/{name}.apk',
                      "size": size, "sha256": "5" * 64}
    return trust, data


class MetadataSchemaTest(unittest.TestCase):
    def test_publisher_lock_excludes_competitors_and_releases_on_error(self):
        with tempfile.TemporaryDirectory() as directory:
            repo = Path(directory)
            renewal.git(repo, "init", "--bare", "-q")
            path = repo / "kitsune-renew.lock"
            for content in (b"", b"retained"):
                path.write_bytes(content)
                with self.assertRaisesRegex(RuntimeError, "interrupted"):
                    with renewal.publisher_lock(repo):
                        with self.assertRaisesRegex(ValueError, "Another renewal"):
                            with renewal.publisher_lock(repo):
                                self.fail("a concurrent renewal took the lock")
                        raise RuntimeError("interrupted")
                with renewal.publisher_lock(repo):
                    pass
                self.assertEqual(path.read_bytes(), content)

    def test_api_credential_is_scoped_to_github_api_and_excluded_from_redirects(self):
        for url, expected in (("https://api.github.com/repos/org/project", "Bearer fixture"),
                              ("https://raw.githubusercontent.com/org/project/branch/feed", None),
                              ("https://github.com/org/project/releases/download/tag/app.apk", None)):
            with self.subTest(url=url), mock.patch.dict(os.environ, GH_TOKEN="fixture"):
                response = io.BytesIO(b"{}")
                response.headers = {}
                with mock.patch.object(urllib.request, "build_opener") as opener:
                    opener.return_value.open.return_value = response
                    self.assertEqual(update.fetch(url, 1024), b"{}")
                    request = opener.return_value.open.call_args.args[0]
                    self.assertEqual(request.get_header("Authorization"), expected)
                    redirected = update.Redirects().redirect_request(request, None, 302, "", {}, url + "/next")
                    self.assertIsNone(redirected.get_header("Authorization"))

    def test_current_signer_has_a_distinct_feed_namespace(self):
        trust = json.loads((update.ROOT / "updates/trust.json").read_bytes())
        version = update.build_info.read_spec(update.ROOT)["product_version"]
        self.assertEqual(trust["default_channel"], "beta" if "-" in version else "stable")
        release = json.loads((update.ROOT / "docs/release-pr16.json").read_bytes())
        pin = hashlib.sha256(base64.b64decode(trust["certificate"], validate=True)).hexdigest()
        self.assertEqual(trust["certificate_sha256"], pin)
        self.assertNotEqual(pin, release["production_certificate_sha256"])
        self.assertEqual(trust["metadata_base"], f"https://raw.githubusercontent.com/{trust['repository']}"
                         f"/update-feed/v1/{trust['application_id']}/{pin}/")

    def test_valid_metadata(self):
        trust, data = fixture()
        update.validate_payload(data, trust, channel="beta", now=1500)

    def test_invalid_metadata_is_rejected(self):
        trust, original = fixture()
        cases = [("schema", True), ("sequence", True), ("sequence", 0), ("sequence", 2**63),
                 ("app_version_code", 31000), ("app_version_code", 2100000001),
                 ("min_sdk", True), ("min_sdk", 0), ("min_sdk", 10001),
                 ("channel", "stable"), ("variant", "debug"), ("application_id", "untrusted.app"),
                 ("certificate_sha256", "b" * 64), ("source_commit", "a" * 8), ("source_dirty", "false"),
                 ("expires_at", 1499), ("issued_at", 2001), ("expires_at", 1000 + update.MAX_VALIDITY + 1),
                 ("release_notes", ""), ("tag", "v31.0"), ("version_name", "../bad")]
        for key, value in cases:
            with self.subTest(key=key, value=value):
                data = dict(original, **{key: value})
                with self.assertRaises(ValueError):
                    update.validate_payload(data, trust, channel="beta", now=1500)

    def test_asset_boundary_and_lengths(self):
        trust, original = fixture()
        for url in ["http://github.com/x/a.apk", "https://github.com.evil.invalid/x.apk",
                    original["manager"]["url"] + "?replacement=1", original["manager"]["url"].replace("manager.apk", "../manager.apk"),
                    original["manager"]["url"].replace("Jordan231111", "other-owner")]:
            data = copy.deepcopy(original)
            data["manager"]["url"] = url
            with self.subTest(url=url), self.assertRaises(ValueError):
                update.validate_payload(data, trust, channel="beta", now=1500)
        for name, field, value in [("manager", "size", 0), ("manager", "size", True),
                                    ("stub", "size", 9 * 1024 * 1024), ("manager", "sha256", "not-a-digest")]:
            data = copy.deepcopy(original)
            data[name][field] = value
            with self.subTest(name=name, field=field), self.assertRaises(ValueError):
                update.validate_payload(data, trust, channel="beta", now=1500)

    def test_unknown_missing_and_duplicate_fields_fail(self):
        trust, data = fixture()
        with self.assertRaises(ValueError):
            update.validate_payload(dict(data, unknown=True), trust, channel="beta", now=1500)
        del data["source_commit"]
        with self.assertRaises(ValueError):
            update.validate_payload(data, trust, channel="beta", now=1500)
        for raw in [b'{"schema":1,"schema":1}', b'{}{}', b'[]', b'\xff', b' ' * (update.MAX_METADATA + 1)]:
            with self.subTest(raw=raw[:30]), self.assertRaises((ValueError, UnicodeError)):
                update.strict_json(raw)

    def test_redirects_do_not_change_authority_or_downgrade_https(self):
        redirect = update.Redirects()
        request = urllib.request.Request("https://github.com/Jordan231111/KitsuneMagisk/releases/download/tag/app.apk")
        for target in ["http://github.com/file", "https://attacker.invalid/file", "https://user:pass@release-assets.githubusercontent.com/file"]:
            with self.subTest(target=target), self.assertRaises(ValueError):
                redirect.redirect_request(request, None, 302, "", {}, target)
        result = redirect.redirect_request(request, None, 302, "", {}, "https://release-assets.githubusercontent.com/file?token=public")
        self.assertEqual(result.host, "release-assets.githubusercontent.com")


class PublishedAssetsTest(unittest.TestCase):
    def test_stable_rejects_a_prerelease(self):
        release = {"immutable": True, "draft": False, "prerelease": True}
        with mock.patch.object(update, "fetch", return_value=json.dumps(release).encode()):
            with self.assertRaisesRegex(ValueError, "regular public"):
                update.published_release({"channel": "stable", "tag": "kitsune-v0.1.0"},
                                         {"repository": "example/project"})

    def setUp(self):
        self.trust, self.metadata = fixture()
        self.release = {"prerelease": True, "assets": [{"name": "manager.apk"}, {"name": "stub.apk"}]}
        self.debug = b"locally tested debug APK"
        self.digest = hashlib.sha256(self.debug).hexdigest()
        self.temporary = tempfile.TemporaryDirectory(prefix="kitsune-publication-test-")
        self.addCleanup(self.temporary.cleanup)
        self.output = Path(self.temporary.name)

    def verify(self, digest=None):
        return update.verify_release_assets(self.release, self.metadata, self.trust, self.output, digest)

    def test_release_only_needs_no_debug_pin(self):
        with mock.patch.object(update, "fetch") as fetch:
            self.assertEqual(self.verify(), {})
            fetch.assert_not_called()

    def test_published_identity_matches_all_signed_build_fields(self):
        info = {key: self.metadata[key] for key in update.BUILD_FIELDS}
        info["channel"] = self.metadata["build_channel"]
        update.verify_published_build(info, self.metadata)
        for key, value in (("source_digest", "1" * 64), ("upstream_version", "30.7"),
                           ("protocol_version", True), ("product_version", "other"), ("variant", "debug"),
                           ("source_dirty", 0), ("application_id", "other.app")):
            with self.subTest(key=key), self.assertRaisesRegex(ValueError, key):
                update.verify_published_build({**info, key: value}, self.metadata)
        with self.assertRaisesRegex(ValueError, "source state"):
            update.verify_published_build({**info, "source_dirty": True}, {**self.metadata, "source_dirty": True})

    def test_debug_requires_explicit_pin_and_exact_published_bytes(self):
        self.release["assets"].append({"name": "app-debug.apk"})
        with mock.patch.object(update, "fetch", return_value=self.debug) as fetch:
            with self.assertRaises(ValueError):
                self.verify()
            fetch.assert_not_called()
            records = self.verify(self.digest)
            self.assertEqual(records["debug"], {"sha256": self.digest, "size": len(self.debug), "update_feed": False})
            self.assertEqual((self.output / "published-debug.apk").read_bytes(), self.debug)
            fetch.assert_called_once_with(
                f'https://github.com/{self.trust["repository"]}/releases/download/{self.metadata["tag"]}/app-debug.apk',
                200 * 1024 * 1024)

    def test_changed_debug_bytes_are_rejected_before_writing(self):
        self.release["assets"].append({"name": "app-debug.apk"})
        with mock.patch.object(update, "fetch", return_value=self.debug + b"changed"):
            with self.assertRaises(ValueError):
                self.verify(self.digest)
        self.assertFalse((self.output / "published-debug.apk").exists())

    def test_pin_does_not_approve_missing_or_extra_apks(self):
        for names in (["manager.apk", "stub.apk"], ["manager.apk", "app-debug.apk"],
                      ["manager.apk", "stub.apk", "app-debug.apk", "test.apk"]):
            self.release["assets"] = [{"name": name} for name in names]
            with self.subTest(names=names), mock.patch.object(update, "fetch") as fetch:
                with self.assertRaises(ValueError):
                    self.verify(self.digest)
                fetch.assert_not_called()

    def test_regular_release_accepts_exact_debug_companion(self):
        self.release["prerelease"] = False
        self.release["assets"].append({"name": "app-debug.apk"})
        with mock.patch.object(update, "fetch", return_value=self.debug):
            records = self.verify(self.digest)
        self.assertEqual(records["debug"]["sha256"], self.digest)
        self.assertFalse(records["debug"]["update_feed"])

    def test_debug_pin_requires_valid_digest(self):
        self.release["assets"].append({"name": "app-debug.apk"})
        for digest in ["", "x" * 64, self.digest + "\n"]:
            with self.subTest(digest=digest), self.assertRaises(ValueError):
                self.verify(digest)


@unittest.skipUnless(shutil.which("java") and shutil.which("keytool"), "Requires JDK for actual signature tests")
class MetadataSignatureTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.temporary = tempfile.TemporaryDirectory(prefix="kitsune-update-signature-test-")
        cls.root = Path(cls.temporary.name)
        cls.config = cls.root / "key.prop"
        key = cls.root / "test.p12"
        env = dict(os.environ, KITSUNE_TEST_PASSWORD="temporary-fixture-only")
        subprocess.run(["keytool", "-genkeypair", "-noprompt", "-keystore", str(key), "-storepass:env", "KITSUNE_TEST_PASSWORD",
                        "-keypass:env", "KITSUNE_TEST_PASSWORD", "-alias", "test", "-keyalg", "RSA", "-keysize", "3072",
                        "-validity", "2", "-dname", "CN=Disposable metadata test"], env=env, check=True, capture_output=True)
        # Java Properties treats Windows path separators as escape characters.
        cls.config.write_text(f"keyStore={key.as_posix()}\nkeyStorePass=temporary-fixture-only\nkeyAlias=test\nkeyPass=temporary-fixture-only\n")
        cls.config.chmod(0o600)
        cert = subprocess.check_output(["keytool", "-exportcert", "-keystore", str(key), "-storepass:env", "KITSUNE_TEST_PASSWORD", "-alias", "test"], env=env)
        cls.trust, cls.data = fixture()
        cls.trust.update(certificate=base64.b64encode(cert).decode(), certificate_sha256=hashlib.sha256(cert).hexdigest())
        cls.data["certificate_sha256"] = cls.trust["certificate_sha256"]
        cls.signed = update.envelope(cls.data, cls.config, cls.trust)

    @classmethod
    def tearDownClass(cls):
        cls.temporary.cleanup()

    def test_real_signature_and_expired_refresh(self):
        self.assertEqual(update.verify_envelope(self.signed, self.trust, channel="beta", now=1500), self.data)
        with self.assertRaises(ValueError):
            update.verify_envelope(self.signed, self.trust, channel="beta", now=3000)
        self.assertEqual(update.verify_envelope(self.signed, self.trust, channel="beta", now=3000, historical=True), self.data)

    def test_publication_checks_all_signed_channels_before_reusing_a_code(self):
        trust = dict(self.trust, metadata_base="https://example.invalid/feeds/")

        def current(url, maximum):
            if url == trust["metadata_base"] + "beta.json":
                return self.signed
            raise urllib.error.HTTPError(url, 404, "Missing", {}, None)

        stable = dict(self.data, channel="stable", sequence=1, issued_at=3000, expires_at=4000)
        with mock.patch.object(update, "fetch", side_effect=current) as fetch:
            update.check_channel_tips(stable, trust, now=3000)
            self.assertEqual({call.args[0] for call in fetch.call_args_list},
                             {trust["metadata_base"] + channel + ".json" for channel in update.CHANNELS})
            for kind in ("manager", "stub"):
                changed = copy.deepcopy(stable)
                changed[kind]["sha256"] = "f" * 64
                with self.subTest(kind=kind), self.assertRaisesRegex(ValueError, "different release on beta"):
                    update.check_channel_tips(changed, trust, now=3000)
            # Each channel can advance at its own pace, even with a newer Beta available.
            older = dict(stable, app_version_code=stable["app_version_code"] - 1)
            update.check_channel_tips(older, trust, now=3000)
            with self.assertRaisesRegex(ValueError, "replay or downgrade"):
                update.check_channel_tips(dict(stable, channel="beta"), trust, now=3000)

    def test_publication_refuses_an_unverifiable_sibling_channel(self):
        trust = dict(self.trust, metadata_base="https://example.invalid/feeds/")
        with mock.patch.object(update, "fetch", return_value=b"{}"), self.assertRaisesRegex(ValueError, "envelope"):
            update.check_channel_tips(dict(self.data, channel="stable"), trust, now=3000)
        error = urllib.error.HTTPError(trust["metadata_base"] + "beta.json", 503, "Unavailable", {}, None)
        with mock.patch.object(update, "fetch", side_effect=error), self.assertRaises(urllib.error.HTTPError):
            update.check_channel_tips(dict(self.data, channel="stable"), trust, now=3000)

    def test_shared_profile_signing_checks_the_live_certificate(self):
        project = self.root / "project"
        (project / "updates").mkdir(parents=True)
        trust_file = project / "updates/trust.json"
        trust_file.write_text(json.dumps(self.trust))
        key = self.root / "test.p12"
        key.chmod(0o600)
        password = self.root / "password"
        password.write_text("temporary-fixture-only\n")
        password.chmod(0o600)
        profile = self.root / "signing.json"
        data = {"schema": 1, "storeType": "PKCS12", "certificateSha256": self.trust["certificate_sha256"],
                "alias": "test", "passwordFile": str(password), "keystore": str(key)}
        profile.write_text(json.dumps(data))
        profile.chmod(0o600)

        read = update.build_info.signing_profile
        with mock.patch.object(update.build_info, "signing_profile", side_effect=lambda path: read(path, project)):
            signed = update.envelope(self.data, profile, self.trust)
        self.assertEqual(self.signed, signed)
        self.assertEqual(self.data, update.verify_envelope(signed, self.trust, channel="beta", now=1500))

        profile.write_text(json.dumps(dict(data, passwordFile=str(project / "password"))))
        with self.assertRaisesRegex(ValueError, "outside the checkout"):
            read(profile, project)
        profile.write_text(json.dumps(dict(data, certificateSha256="0" * 64)))
        with self.assertRaisesRegex(ValueError, "profile does not match"):
            read(profile, project)
        trust_file.write_text(json.dumps(dict(self.trust, certificate_sha256="0" * 64)))
        with self.assertRaisesRegex(ValueError, "Keystore certificate does not match"):
            read(profile, project)

    def publisher_clone(self, root, signed):
        trust = dict(self.trust)
        trust["metadata_base"] = (f"https://raw.githubusercontent.com/{trust['repository']}/update-feed/"
                                  f"v1/{trust['application_id']}/{trust['certificate_sha256']}/")
        channel = renewal.feed_path(trust, "beta")
        work = root / "work"
        work.mkdir()
        renewal.git(work, "init", "-q", "-b", "update-feed")
        for k, v in (("user.email", "test@example.invalid"), ("user.name", "Test publisher")):
            renewal.git(work, "config", k, v)
        file = work / channel
        file.parent.mkdir(parents=True)
        file.write_bytes(signed)
        renewal.git(work, "add", channel)
        renewal.git(work, "commit", "-qm", "Signed initial promotion")
        remote, state = root / "remote.git", root / "publisher.git"
        renewal.git(root, "clone", "-q", "--bare", str(work), str(remote))
        renewal.git(root, "clone", "-q", "--bare", str(remote), str(state))
        renewal.git(state, "config", f"url.{remote.as_uri()}.insteadOf", f"https://github.com/{trust['repository']}.git")
        renewal.git(state, "config", "user.name", "Test publisher")
        renewal.git(state, "config", "user.email", "test@example.invalid")
        return trust, work, remote, state, channel

    def test_renewal_history_rejects_withdrawal_rollback_and_forgery(self):
        with tempfile.TemporaryDirectory() as directory:
            trust, work, _, _, channel = self.publisher_clone(Path(directory), self.signed)
            anchor = renewal.revision(work, "rev-parse", "HEAD")
            altered = update.envelope(dict(self.data, sequence=1), self.config, trust)
            same_sequence = update.envelope(dict(self.data, release_notes="Changed notes"), self.config, trust)
            future = update.envelope(dict(self.data, sequence=3, issued_at=5000, expires_at=6000), self.config, trust)
            for replacement in (None, altered, same_sequence, future, b"{}", b'{"schema":1,"schema":1}'):
                with self.subTest(replacement=str(replacement)[:20]):
                    renewal.git(work, "reset", "--hard", anchor)
                    if replacement is None:
                        (work / channel).unlink()
                    else:
                        (work / channel).write_bytes(replacement)
                    renewal.git(work, "commit", "-qam", "Change signed channel")
                    with self.assertRaises((ValueError, subprocess.CalledProcessError)):
                        renewal.history(work, "HEAD", "beta", trust, 3000, {})

    def test_competing_publication_and_withdrawn_branch_cannot_be_overwritten(self):
        with tempfile.TemporaryDirectory() as directory:
            _, _, remote, state, channel = self.publisher_clone(Path(directory), self.signed)
            base = renewal.revision(state, "rev-parse", renewal.FEED_REF)
            first = renewal.publish(state, str(remote), base, {channel: b"first"})
            with self.assertRaises(subprocess.CalledProcessError):
                renewal.publish(state, str(remote), base, {channel: b"stale"})
            self.assertEqual(first, renewal.revision(remote, "rev-parse", renewal.FEED_REF))
            renewal.git(remote, "update-ref", "-d", renewal.FEED_REF)
            with self.assertRaises(subprocess.CalledProcessError):
                renewal.publish(state, str(remote), base, {channel: b"restore branch"})

    def test_public_readback_accepts_only_the_committed_bytes(self):
        trust = {"metadata_base": "https://example.invalid/feeds/"}
        changes = {"beta": (b"old", b"new")}
        with mock.patch.object(update, "fetch", side_effect=[b"old", b"new"]), mock.patch.object(renewal.time, "sleep"):
            renewal.confirm_publication("commit", trust, changes)
        with mock.patch.object(update, "fetch", return_value=b"other"), self.assertRaisesRegex(ValueError, "unexpected"):
            renewal.confirm_publication("commit", trust, changes)
        with mock.patch.object(update, "fetch", side_effect=OSError), mock.patch.object(
                renewal.time, "monotonic", side_effect=[0, 400]), self.assertRaisesRegex(ValueError, "read-back"):
            renewal.confirm_publication("commit", trust, changes)

    def test_publisher_checks_and_renews_attested_release_with_expired_feed(self):
        with tempfile.TemporaryDirectory() as directory, ExitStack() as stack:
            root = Path(directory)
            metadata = copy.deepcopy(self.data)
            source = {k: metadata[k] for k in update.BUILD_FIELDS if k not in ("variant", "build_id")}
            source.update(channel=metadata["build_channel"], release_tag=metadata["tag"],
                          capabilities=[], debug_capabilities=[])
            info = update.build_info.variant_info(source, "release")
            metadata["build_id"] = info["build_id"]
            stub = b"local fixture stub"
            manager = root / "manager.apk"
            with update.zipfile.ZipFile(manager, "w") as archive:
                archive.writestr("assets/build-info.json", json.dumps(info))
                archive.writestr("assets/stub.apk", stub)
            blobs = {"manager": manager.read_bytes(), "stub": stub}
            for kind, data in blobs.items():
                metadata[kind].update(size=len(data), sha256=hashlib.sha256(data).hexdigest())
            signed = update.envelope(metadata, self.config, self.trust)
            trust, work, remote, state, channel = self.publisher_clone(root, signed)
            canary = renewal.feed_path(trust, "canary")
            (work / canary).write_bytes(update.envelope(dict(metadata, channel="canary"), self.config, trust))
            renewal.git(work, "add", canary)
            renewal.git(work, "commit", "-qm", "Initial canary promotion")
            renewal.git(work, "push", str(remote), renewal.FEED_REF)
            receipt = {"schema": "kitsune.release.v1", "source": source, "eligible_channels": ["beta", "canary"],
                       "verified_at": datetime.fromtimestamp(900, timezone.utc).isoformat(), "artifacts": {}}
            for label, kind in (("release", "manager"), ("stub_release", "stub")):
                receipt["artifacts"][label] = {"sha256": metadata[kind]["sha256"],
                                               "certificate_sha256": trust["certificate_sha256"]}
            release = {"tag_name": metadata["tag"], "immutable": True, "draft": False,
                       "published_at": datetime.fromtimestamp(1050, timezone.utc).isoformat(),
                       "assets": [{"name": n} for n in ("manager.apk", "stub.apk", "release-info.json")]}
            tag_ref = {"type": "commit", "sha": metadata["source_commit"]}
            def fetch(url, maximum):
                if url.startswith(trust["metadata_base"]):
                    name = url.removeprefix(trust["metadata_base"]).removesuffix(".json")
                    return renewal.git(remote, "show", f"{renewal.FEED_REF}:{renewal.feed_path(trust, name)}")
                if "/releases/tags/" in url:
                    raw = json.dumps(receipt).encode()
                    release["assets"][-1].update(size=len(raw), digest="sha256:" + hashlib.sha256(raw).hexdigest())
                    return json.dumps(release).encode()
                if "/git/ref/tags/" in url:
                    return json.dumps({"object": tag_ref}).encode()
                if url.endswith("/release-info.json"):
                    return json.dumps(receipt).encode()
                return {metadata[kind]["url"]: blob for kind, blob in blobs.items()}[url]
            def badging(arguments):
                is_manager = arguments[-1].name == "published-manager.apk"
                code, version = (metadata["app_version_code"], metadata["version_name"]) if is_manager else (1, "1.0")
                return f"package: name='{trust['application_id']}' versionCode='{code}' versionName='{version}'\nsdkVersion:'23'\n"
            stack.enter_context(mock.patch.object(update, "fetch", side_effect=fetch))
            stack.enter_context(mock.patch.object(update.baseline, "find_build_tool", side_effect=lambda name, _: name))
            stack.enter_context(mock.patch.object(update.baseline, "signer_certificate", return_value=trust["certificate_sha256"]))
            stack.enter_context(mock.patch.object(update.baseline, "run", side_effect=badging))
            now = 30 * renewal.DAY
            stack.enter_context(mock.patch.object(renewal.time, "time", return_value=now))
            # Verify a real external signing profile against the disposable test trust root.
            project = root / "project"
            (project / "updates").mkdir(parents=True)
            (project / "updates/trust.json").write_text(json.dumps(trust))
            profile = root / "profile.json"
            password = root / "password"
            password.write_text("temporary-fixture-only\n")
            profile.write_text(json.dumps({"schema": 1, "storeType": "PKCS12", "keystore": str(self.root / "test.p12"),
                                           "alias": "test", "certificateSha256": trust["certificate_sha256"],
                                           "passwordFile": str(password)}))
            for sensitive in (profile, password, self.root / "test.p12"):
                sensitive.chmod(0o600)
            real_reader = update.build_info.signing_profile
            stack.enter_context(mock.patch.object(update.build_info, "signing_profile",
                                                  side_effect=lambda path: real_reader(path, project)))
            original = renewal.revision(remote, "rev-parse", renewal.FEED_REF)
            stable = dict(metadata, channel="stable")
            with mock.patch.dict(receipt, eligible_channels=["beta", "stable"]), mock.patch.object(
                    update, "inspect_published", wraps=update.inspect_published) as inspect:
                cache = {}
                with mock.patch.dict(release, prerelease=True):
                    renewal.check_artifacts(metadata, metadata["issued_at"], trust, cache)
                    with self.assertRaisesRegex(ValueError, "regular public"):
                        renewal.check_artifacts(stable, stable["issued_at"], trust, cache)
                with mock.patch.dict(release, prerelease=False):
                    renewal.check_artifacts(stable, stable["issued_at"], trust, cache)
                    with self.assertRaisesRegex(ValueError, "qualification window"):
                        renewal.check_artifacts(stable, 900 + 7 * renewal.DAY + 1, trust, cache)
                self.assertEqual(inspect.call_count, 1)
            args = SimpleNamespace(feed=state, channel=None, config=profile, publish=False,
                                   days=14, renew_before_days=5, anchor=original)
            renewal.run(args, trust)
            self.assertEqual(original, renewal.revision(remote, "rev-parse", renewal.FEED_REF))
            args.publish = True
            for change in ("withdrawn", "unqualified", "changed-bytes", "moved-tag", "wrong-signer", "unpublished"):
                with self.subTest(change=change), ExitStack() as failure:
                    if change == "withdrawn":
                        failure.enter_context(mock.patch.dict(release, immutable=False))
                    elif change == "unqualified":
                        failure.enter_context(mock.patch.dict(receipt, eligible_channels=["beta"]))
                    elif change == "changed-bytes":
                        failure.enter_context(mock.patch.dict(blobs, stub=b"corrupted"))
                    elif change == "moved-tag":
                        failure.enter_context(mock.patch.dict(tag_ref, sha="f" * 40))
                    elif change == "wrong-signer":
                        failure.enter_context(mock.patch.object(update.baseline, "signer_certificate", return_value="0" * 64))
                    else:
                        failure.enter_context(mock.patch.object(args, "channel", ["stable"]))
                    with self.assertRaises(ValueError):
                        renewal.run(args, trust)
                    self.assertEqual(original, renewal.revision(remote, "rev-parse", renewal.FEED_REF))
            renewal.run(args, trust)
            new = renewal.revision(remote, "rev-parse", renewal.FEED_REF)
            self.assertNotEqual(original, new)
            self.assertEqual(original, renewal.revision(remote, "rev-parse", new + "^"))
            self.assertEqual({channel, canary}, set(renewal.git(remote, "diff", "--name-only", original, new).decode().splitlines()))
            for name in ("beta", "canary"):
                envelope = renewal.git(remote, "show", f"{new}:{renewal.feed_path(trust, name)}")
                self.assertEqual(update.verify_envelope(envelope, trust, channel=name, now=now),
                                 dict(metadata, channel=name, sequence=3, issued_at=now, expires_at=now + 14 * renewal.DAY))
            renewal.run(args, trust)
            self.assertEqual(new, renewal.revision(remote, "rev-parse", renewal.FEED_REF))
            renewal.git(remote, "update-ref", renewal.FEED_REF, original, new)
            with self.assertRaises(subprocess.CalledProcessError):
                renewal.run(args, trust)

    def test_changed_payload_and_signature_are_rejected(self):
        for key in ("payload", "signature"):
            outer = json.loads(self.signed)
            raw = bytearray(base64.b64decode(outer[key]))
            raw[0] ^= 1
            outer[key] = base64.b64encode(raw).decode()
            with self.subTest(key=key), self.assertRaises((ValueError, subprocess.CalledProcessError)):
                update.verify_envelope(json.dumps(outer).encode(), self.trust, channel="beta", now=1500)

    def test_unknown_key_and_channel_are_rejected(self):
        with self.assertRaises(ValueError):
            update.verify_envelope(self.signed, dict(self.trust, certificate_sha256="0" * 64), channel="beta", now=1500)
        with self.assertRaises(ValueError):
            update.verify_envelope(self.signed, self.trust, channel="stable", now=1500)


if __name__ == "__main__":
    unittest.main()
