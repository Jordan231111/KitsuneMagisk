import copy
import datetime
import hashlib
import json
import os
from pathlib import Path
import sys
import tempfile
from types import SimpleNamespace
import unittest
from unittest import mock
import uuid

from tools import build_info, release


class ReleaseQualificationTest(unittest.TestCase):
    def test_candidate_requires_a_production_profile_before_building(self):
        with mock.patch.dict(os.environ, ANDROID_SIGNING_PROFILE=""), \
                mock.patch.object(release.subprocess, "run") as run:
            with self.assertRaisesRegex(ValueError, "ANDROID_SIGNING_PROFILE"):
                release.candidate(SimpleNamespace(ci_run=5))
            run.assert_not_called()
        profile = self.root / "lab.prop"
        profile.touch()
        with mock.patch.dict(os.environ, ANDROID_SIGNING_PROFILE=str(profile)), \
                self.assertRaisesRegex(ValueError, "production JSON"):
            release.candidate(SimpleNamespace(ci_run=5))

    def test_candidate_checks_ci_and_source_before_signing_and_never_issues_a_receipt(self):
        profile = self.root / "signing.json"
        profile.touch()
        pin = "a" * 64
        (self.root / "updates").mkdir()
        self.save("updates/trust.json", {"repository": "org/repo", "certificate_sha256": pin})
        (self.root / "out").mkdir()
        info = dict(self.info, version_name="test")
        args = SimpleNamespace(ci_run=5)
        package = dict(certificate_sha256=pin, path="/private/app-release.apk", sha256="f" * 64)
        with mock.patch.dict(os.environ, ANDROID_SIGNING_PROFILE=str(profile)), \
                mock.patch.object(release, "ROOT", self.root), \
                mock.patch.object(build_info, "identity", return_value=info) as identity, \
                mock.patch.object(build_info, "signing_profile") as signing, \
                mock.patch.object(release, "verify_ci", return_value={"tested_sha": "b" * 40}) as ci, \
                mock.patch.object(release.baseline, "read_manifest", return_value={}), \
                mock.patch.object(release.baseline, "verify_source"), \
                mock.patch.object(release.baseline, "find_build_tool"), \
                mock.patch.object(release.baseline, "verify_artifacts", return_value={"release": package}), \
                mock.patch.object(release, "inventory"), \
                mock.patch.object(release.subprocess, "run") as run:
            ci.side_effect = ValueError("untested source")
            with self.assertRaisesRegex(ValueError, "untested"):
                release.candidate(args)
            signing.assert_not_called()
            run.assert_not_called()
            ci.side_effect = None
            identity.side_effect = [info, info, dict(info, source_dirty=True)]
            with self.assertRaisesRegex(ValueError, "changed"):
                release.candidate(args)
            self.assertEqual(run.call_count, 1)
            identity.side_effect = None
            package["certificate_sha256"] = "c" * 64
            with self.assertRaisesRegex(ValueError, "signer"):
                release.candidate(args)
            summary = self.root / "out/candidate-build.json"
            self.assertFalse(summary.exists())
            package["certificate_sha256"] = pin
            run.reset_mock()
            release.candidate(args)
            self.assertEqual([call.args[0][2:] for call in run.call_args_list],
                             [["all"], ["-r", "-c", str(profile.resolve()), "all"]])
            result = json.loads(summary.read_text())
            self.assertEqual(result["sha256"], {"app-release.apk": "f" * 64})
            self.assertNotIn("eligible_channels", result)
            self.assertNotIn(str(profile), summary.read_text())
            self.assertFalse((self.root / "out/release-info.json").exists())

    def test_inventory_uses_current_python_for_each_locked_workspace(self):
        output = self.root / "inventory.json"
        identity = dict(self.info, product_name="KitsuneMagisk Next", version_name="test")
        with mock.patch.object(build_info, "identity", return_value=identity), \
                mock.patch.object(release.subprocess, "check_output", return_value=b'{"packages":[]}') as run:
            release.inventory(SimpleNamespace(output=output))
        self.assertEqual(run.call_args_list, [
            mock.call([sys.executable, str(release.ROOT / "scripts/env.py"), "cargo", "metadata",
                       "--locked", "--format-version", "1", "--manifest-path",
                       str((release.ROOT / lock).with_name("Cargo.toml"))], cwd=release.ROOT)
            for lock in release.LOCKFILES
        ])
        self.assertEqual(json.loads(output.read_text())["components"], [])

    def setUp(self):
        self.temporary = tempfile.TemporaryDirectory(prefix="kitsune-release-")
        self.addCleanup(self.temporary.cleanup)
        self.root = Path(self.temporary.name)
        self.info = {"source_commit": "a" * 40, "source_dirty": False,
                     "product_version": "0.1.0-dev", "capabilities": [], "debug_capabilities": []}
        self.artifacts = {"debug": {"sha256": "b" * 64}, "release": {"sha256": "c" * 64}}
        self.record = {"schema": release.device_qualification.SCHEMA,
                       "artifact": {"sha256": "c" * 64, "build": build_info.variant_info(self.info, "release")},
                       "guest": {"api": 35, "abi": "arm64-v8a", "page_size": 16384, "selinux": "Enforcing"},
                       "boots": [{"id": str(uuid.uuid4()), "phase": phase} for phase in ("setup", "accepted")]}
        self.policy = {"runtime": {"avd": {"variant": "release", "guest": dict(self.record["guest"]), "cold_boots": 2}}}
        self.acceptance = {"schema": 1, "source_commit": self.info["source_commit"],
                           "checks": {name: {"command": "test-command", "exit_code": 0,
                                             "log": self.save(f"{name}.log", b"test output\n")}
                                      for name in release.CHECKS},
                           "runtime": {"avd": self.save("avd.json", self.record)},
                           "mumu_lifecycle": self.save("lifecycle.json", {
                               "source_commit": self.info["source_commit"], "apk_sha256": "c" * 64,
                               **{key: True for key in ("suite_passed", "upgrade_preserved_data", "vendor_root_disabled",
                                                       "uninstall_passed", "original_disks_restored", "original_settings_restored")}})}

    def save(self, name, data):
        if not isinstance(data, bytes):
            data = json.dumps(data).encode()
        (self.root / name).write_bytes(data)
        return {"path": name, "sha256": hashlib.sha256(data).hexdigest()}

    def verify(self):
        release.verify_acceptance(self.acceptance, self.root, self.info, self.artifacts, self.policy)

    def test_exact_accepted_matrix(self):
        self.verify()

    def test_changed_evidence_is_rejected(self):
        (self.root / "avd.json").write_text("{}")
        with self.assertRaisesRegex(ValueError, "Evidence bytes changed"):
            self.verify()

    def test_missing_failed_or_empty_host_check_is_rejected(self):
        for change in ("missing", "failed", "empty", "boolean"):
            original = copy.deepcopy(self.acceptance)
            if change == "missing":
                del self.acceptance["checks"]["host"]
            elif change == "empty":
                self.acceptance["checks"]["host"]["log"] = self.save("empty.log", b"")
            else:
                self.acceptance["checks"]["host"]["exit_code"] = False if change == "boolean" else 1
            with self.subTest(change=change), self.assertRaises(ValueError):
                self.verify()
            self.acceptance = original

    def test_runtime_requires_exact_apk_and_build_identity(self):
        for field, value in (("sha256", "d" * 64), ("build", {**self.record["artifact"]["build"], "source_dirty": True})):
            record = copy.deepcopy(self.record)
            record["artifact"][field] = value
            self.acceptance["runtime"]["avd"] = self.save("avd.json", record)
            with self.subTest(field=field), self.assertRaisesRegex(ValueError, "different bytes"):
                self.verify()

    def test_runtime_cannot_reuse_boots_or_change_target(self):
        for change in ("same-boot", "incomplete", "page-size", "selinux"):
            record = copy.deepcopy(self.record)
            if change == "same-boot":
                record["boots"][1]["id"] = record["boots"][0]["id"]
            elif change == "incomplete":
                record["boots"][1]["phase"] = "cold-boot"
            elif change == "page-size":
                record["guest"]["page_size"] = 4096
            else:
                record["guest"]["selinux"] = "Permissive"
            self.acceptance["runtime"]["avd"] = self.save("avd.json", record)
            with self.subTest(change=change), self.assertRaises(ValueError):
                self.verify()

    def test_unrestored_emulator_is_not_accepted(self):
        entry = self.acceptance["mumu_lifecycle"]
        data = json.loads(release.read_evidence(entry, self.root))
        data["original_disks_restored"] = False
        self.acceptance["mumu_lifecycle"] = self.save("lifecycle.json", data)
        with self.assertRaisesRegex(ValueError, "original_disks_restored"):
            self.verify()

    def test_debug_lifecycle_cannot_qualify_release_system_mode(self):
        data = json.loads(release.read_evidence(self.acceptance["mumu_lifecycle"], self.root))
        data["apk_sha256"] = self.artifacts["debug"]["sha256"]
        self.acceptance["mumu_lifecycle"] = self.save("lifecycle.json", data)
        with self.assertRaisesRegex(ValueError, "different source or release APK"):
            self.verify()

    def test_a_scoped_suite_does_not_qualify_the_complete_suite(self):
        data = json.loads(release.read_evidence(self.acceptance["mumu_lifecycle"], self.root))
        data.update(suite_passed=False, ordinary_lifecycle_and_instrumentation_passed=True)
        self.acceptance["mumu_lifecycle"] = self.save("lifecycle.json", data)
        with self.assertRaisesRegex(ValueError, "suite_passed$"):
            self.verify()

    def test_old_source_and_missing_runtime_are_rejected(self):
        self.acceptance["source_commit"] = "e" * 40
        with self.assertRaises(ValueError):
            self.verify()
        self.acceptance["source_commit"] = self.info["source_commit"]
        self.acceptance["runtime"].clear()
        with self.assertRaises(ValueError):
            self.verify()

    def test_evidence_cannot_escape_through_paths_or_links(self):
        entry = self.save("log", b"log")
        with tempfile.TemporaryDirectory() as outside:
            file = Path(outside) / "log"
            file.write_bytes(b"log")
            (self.root / "link").symlink_to(file)
            for path in (str(file), "../log", "link"):
                with self.subTest(path=path), self.assertRaises(ValueError):
                    release.read_evidence({**entry, "path": path}, self.root)

    def audit_fixture(self):
        audits = {}
        for index, lock in enumerate(release.LOCKFILES):
            path = self.root / lock
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_text("lockfile fixture")
            report = {"vulnerabilities": {"count": 0, "found": False, "list": []}, "warnings": {}}
            audits[lock] = {"lock_sha256": release.baseline.sha256(path),
                            "checked_at": datetime.datetime.now(datetime.timezone.utc).isoformat(),
                            "report": self.save(f"audit-{index}.json", report)}
        return {"audits": audits}

    def test_audit_requires_all_current_lockfiles(self):
        evidence = self.audit_fixture()
        release.verify_audits(evidence, self.root, self.root)
        (self.root / release.LOCKFILES[0]).write_text("changed dependency")
        with self.assertRaisesRegex(ValueError, "predates"):
            release.verify_audits(evidence, self.root, self.root)

    def test_audit_rejects_a_regression_to_vulnerable_rsa(self):
        evidence = self.audit_fixture()
        report = {"vulnerabilities": {"count": 1, "found": True, "list": [
            {"advisory": {"id": "RUSTSEC-2023-0071"}, "package": {"name": "rsa"}}]}, "warnings": {}}
        entry = self.save("rsa.json", report)
        evidence["audits"][release.LOCKFILES[0]]["report"] = entry
        with self.assertRaisesRegex(ValueError, "Security advisory"):
            release.verify_audits(evidence, self.root, self.root)

    def test_stale_audit_is_rejected(self):
        evidence = self.audit_fixture()
        evidence["audits"][release.LOCKFILES[0]]["checked_at"] = "2020-01-01T00:00:00+00:00"
        with self.assertRaisesRegex(ValueError, "seven days"):
            release.verify_audits(evidence, self.root, self.root)

    def test_receipt_rejects_changed_bytes_and_stable_relabel(self):
        apk, stub = self.root / "app.apk", self.root / "stub.apk"
        apk.write_bytes(b"tested manager")
        stub.write_bytes(b"tested stub")
        receipt = {"schema": "kitsune.release.v1", "source": self.info,
                   "eligible_channels": ["beta", "stable"], "production_blockers": ["physical qualification"],
                   "historical_gate": {"passed": False},
                   "verified_at": datetime.datetime.now(datetime.timezone.utc).isoformat(),
                   "artifacts": {"release": {"sha256": release.baseline.sha256(apk)},
                                 "stub_release": {"sha256": release.baseline.sha256(stub)}}}
        release.verify_receipt(receipt, self.info, apk, stub, "beta")
        with self.assertRaisesRegex(ValueError, "unresolved"):
            release.verify_receipt(receipt, self.info, apk, stub, "stable")
        apk.write_bytes(b"rebuilt manager")
        with self.assertRaisesRegex(ValueError, "different|differ"):
            release.verify_receipt(receipt, self.info, apk, stub, "beta")

    def test_simulated_milestone_leaves_physical_claims_open(self):
        policy = {"simulated_device_milestone": {
            "app_version_code": 31025, "unverified_physical_features": ["ORD-003", "BOOT-006"]}}
        info = {"app_version_code": 31025}
        gaps = [{"kind": "unqualified-target", "feature": "ORD-003"}]
        report = {"passed": False, "gaps": gaps}
        self.assertTrue(release.stable_history_passes(info, report, policy))
        self.assertFalse(report["passed"])
        self.assertFalse(release.stable_history_passes({"app_version_code": 31026}, report, policy))
        for other in ({"kind": "unqualified-target", "feature": "new-target"},
                      {"kind": "unresolved-archive-disposition", "limit": "original-binary-source"},
                      {"kind": "missing-qualification-blocker", "feature": "ORD-003"}):
            with self.subTest(other=other):
                self.assertFalse(release.stable_history_passes(info, {"passed": False, "gaps": gaps + [other]}, policy))

    def test_qualified_rc_cannot_be_relabelled_stable(self):
        apk, stub = self.root / "manager.apk", self.root / "stub.apk"
        apk.write_bytes(b"tested manager")
        stub.write_bytes(b"tested stub")
        source = dict(self.info, product_version="1.0.0-rc.1")
        cert = json.loads((release.ROOT / "updates/trust.json").read_text())["certificate_sha256"]
        receipt = {"schema": "kitsune.release.v1", "source": source,
                   "eligible_channels": ["beta", "stable"], "production_blockers": [],
                   "historical_gate": {"passed": True},
                   "verified_at": datetime.datetime.now(datetime.timezone.utc).isoformat(),
                   "artifacts": {"release": {"sha256": release.baseline.sha256(apk), "certificate_sha256": cert},
                                 "stub_release": {"sha256": release.baseline.sha256(stub)}}}
        release.verify_receipt(receipt, source, apk, stub, "beta")
        with self.assertRaisesRegex(ValueError, "Stable promotion"):
            release.verify_receipt(receipt, source, apk, stub, "stable")

    def disposable_fixture(self):
        self.policy = json.loads((release.ROOT / "docs/release-policy.json").read_text())
        scope = self.policy["disposable_emulator_milestone"]
        self.info.update(scope["identity"])
        self.acceptance["runtime"] = {}
        cert = self.policy["signing_recovery"]["certificate_sha256"]
        self.artifacts["release"]["certificate_sha256"] = cert
        lifecycle = json.loads(release.read_evidence(self.acceptance["mumu_lifecycle"], self.root))
        del lifecycle["original_disks_restored"], lifecycle["original_settings_restored"]
        lifecycle["runs"] = {}
        for name, target in self.policy["runtime"].items():
            variant = target["variant"]
            sha = self.artifacts[variant]["sha256"]
            build = build_info.variant_info(self.info, variant)
            start = datetime.datetime.now(datetime.timezone.utc) - datetime.timedelta(hours=1)
            phases = ["setup"] + ["cold-boot"] * (target["cold_boots"] - 2) + ["accepted"]
            boots = [{"id": str(uuid.uuid4()), "phase": phase,
                      "at": (start + datetime.timedelta(minutes=i)).isoformat()}
                     for i, phase in enumerate(phases)]
            record = {"schema": release.device_qualification.SCHEMA, "boots": boots,
                      "guest": dict(target["guest"], kernel="test", fingerprint="test"),
                      "artifact": {"build": build, "sha256": sha}}
            self.acceptance["runtime"][name] = self.save(name + ".json", record)
            if name not in scope["runtime"].values():
                continue
            index = 2 if variant == "debug" else 3
            stock = {"fingerprint": "test", "settings": {"vmRootEnable": True, "systemFilePermissionType": 1},
                     "files": {**dict.fromkeys(release.SYSTEM_PATHS, "absent"),
                               **dict.fromkeys(release.STOCK_CONTROLS, "d" * 64)}}
            run = {"instance_id": index, "disposable": True, "suite_passed": True, "instance_deleted": True,
                   "vendor_root_disabled": True, "uninstall_passed": True, "installed_sha256": sha,
                   "backend": self.save(variant + "-backend.json", build),
                   "launches": [{"instance_id": index, "adb_port": 26624 + 32 * index, "boot_id": boot["id"],
                                 "vendor_root": False} for boot in boots]}
            for phase in ("before", "after"):
                run[phase] = self.save(f"{variant}-{phase}.json",
                                       dict(instance_id=index, boot_id=str(uuid.uuid4()),
                                            state=stock, runtime_absent=True))
            lifecycle["runs"][variant] = self.save(variant + "-run.json", run)
            if variant == "release":
                before = dict(scope["upgrade_from"], application_id=self.info["application_id"], uid=10101,
                              certificate_sha256=cert, theme="FRAXURE", channel="beta")
                lifecycle["upgrade"] = self.save("upgrade.json", {
                    "before": before, "after": dict(before, app_version_code=self.info["app_version_code"], sha256=sha),
                    "instance_id": index, "boot_id": boots[0]["id"]})
        self.acceptance["mumu_lifecycle"] = self.save("lifecycle.json", lifecycle)
        return scope

    def test_disposable_guests_require_both_signers_and_the_full_avd_matrix(self):
        scope = self.disposable_fixture()
        self.verify()
        self.assertEqual(10, len(self.acceptance["runtime"]))
        self.assertIsNone(release.single_guest_milestone(self.info, self.policy))
        self.assertEqual(31031, scope["upgrade_from"]["app_version_code"])
        self.assertEqual("a44023c6025137211d4bfbab4cd1cb19ec8f8722b5fcd80250994ce085903dfb",
                         scope["upgrade_from"]["sha256"])
        for name in list(self.acceptance["runtime"]):
            value = self.acceptance["runtime"].pop(name)
            with self.subTest(name=name), self.assertRaisesRegex(ValueError, "matrix"):
                self.verify()
            self.acceptance["runtime"][name] = value

    def test_disposable_matrix_rejects_reused_or_stale_avd_boots(self):
        self.disposable_fixture()
        runtime = self.acceptance["runtime"]
        name = "avd-35-4k-debug"
        record = json.loads(release.read_evidence(runtime[name], self.root))
        other = json.loads(release.read_evidence(runtime["avd-29-4k-debug"], self.root))
        original = record["boots"][0].copy()
        for change, error in ((dict(id=other["boots"][0]["id"].upper()), "Reused"),
                              (dict(at="2020-01-01T00:00:00+00:00"), "seven days")):
            record["boots"][0] = dict(original, **change)
            runtime[name] = self.save("changed.json", record)
            with self.subTest(change=change), self.assertRaisesRegex(ValueError, error):
                self.verify()

    def test_disposable_lifecycle_rejects_missing_evidence_and_stock_drift(self):
        self.disposable_fixture()
        for failure in ("permanent", "reused", "adb", "boot", "vendor", "settings", "residue",
                        "stock", "daemon", "version", "instance_deleted", "suite_passed", "uninstall_passed"):
            run = json.loads((self.root / "release-run.json").read_text())
            lifecycle = json.loads((self.root / "lifecycle.json").read_text())
            after = json.loads((self.root / "release-after.json").read_text())
            if failure == "permanent":
                run["instance_id"] = 1
            elif failure == "reused":
                run["instance_id"] = 2
            elif failure == "adb":
                run["launches"][1]["adb_port"] = 26657
            elif failure == "boot":
                after["boot_id"] = run["launches"][0]["boot_id"]
            elif failure == "vendor":
                run["launches"][2]["vendor_root"] = True
            elif failure == "settings":
                after["state"]["settings"]["vmRootEnable"] = False
            elif failure == "residue":
                after["state"]["files"]["/system/etc/init/magisk"] = "present"
            elif failure == "stock":
                after["state"]["files"]["/system/bin/su"] = "f" * 64
            elif failure == "daemon":
                after["runtime_absent"] = False
            elif failure == "version":
                run["installed_sha256"] = "d" * 64
            else:
                run[failure] = False
            run["after"] = self.save("changed-after.json", after)
            lifecycle["runs"]["release"] = self.save("changed-run.json", run)
            self.acceptance["mumu_lifecycle"] = self.save("changed-lifecycle.json", lifecycle)
            with self.subTest(failure=failure), self.assertRaises(ValueError):
                self.verify()

    def test_31036_discloses_only_the_four_unverified_physical_claims(self):
        self.disposable_fixture()
        gaps = [{"kind": "unqualified-target", "feature": name}
                for name in ("ZYG-003-device", "BOOT-006", "ORD-003", "ORD-004")]
        ledger = {"passed": False, "gaps": gaps}
        self.assertTrue(release.stable_history_passes(self.info, ledger, self.policy))
        self.assertFalse(ledger["passed"])
        for change in (dict(source_dirty=True), dict(app_version_code=31032), dict(app_version_code=31033),
                       dict(app_version_code=31035), dict(app_version_code=31037),
                       dict(protocol_version=2), dict(product_version="0.1.2"), dict(upstream_commit="e" * 40)):
            self.assertFalse(release.stable_history_passes(dict(self.info, **change), ledger, self.policy))
        for gap in (dict(kind="deferred-feature", feature="ORD-003"),
                    dict(kind="unqualified-target", feature="unknown")):
            self.assertFalse(release.stable_history_passes(self.info, dict(ledger, gaps=gaps+[gap]), self.policy))

    def single_guest_fixture(self):
        self.policy = json.loads((release.ROOT / "docs/release-policy.json").read_text())
        scope = self.policy["single_guest_milestone"]
        self.info.update(scope["identity"])
        cert = self.policy["signing_recovery"]["certificate_sha256"]
        self.artifacts["release"]["certificate_sha256"] = cert
        lifecycle = json.loads(release.read_evidence(self.acceptance["mumu_lifecycle"], self.root))
        original = {"system.qcow2": "1" * 64, "data.qcow2": "2" * 64, "setting/vm.json": "3" * 64}
        lifecycle.update(instance_id=2, disposable=True, original=original, runs={})
        self.acceptance["runtime"] = {}
        for name, target in scope["runtime"].items():
            expected = self.policy["runtime"][target]
            variant = expected["variant"]
            build = build_info.variant_info(self.info, variant)
            sha = self.artifacts[variant]["sha256"]
            start = datetime.datetime.now(datetime.timezone.utc) - datetime.timedelta(hours=1)
            boots = [{"id": str(uuid.uuid4()), "phase": phase,
                      "at": (start + datetime.timedelta(minutes=i)).isoformat()}
                     for i, phase in enumerate(("setup", "cold-boot", "accepted"))]
            record = {"schema": release.device_qualification.SCHEMA, "boots": boots,
                      "guest": dict(expected["guest"], kernel="4.19", fingerprint="test"),
                      "artifact": {"build": build, "sha256": sha}}
            self.acceptance["runtime"][name] = self.save(name + ".json", record)
            run = {"instance_id": 2, "boot_ids": [boot["id"] for boot in boots],
                   "installed_sha256": sha, "backend": self.save(variant + "-backend.json", build),
                   "suite_passed": True, "vendor_root_disabled": True, "uninstall_passed": True,
                   "restored": original}
            lifecycle["runs"][variant] = self.save(variant + "-run.json", run)
            if variant == "release":
                before = dict(scope["upgrade_from"], application_id=self.info["application_id"],
                              uid=10101, certificate_sha256=cert, theme="FRAXURE", channel="beta")
                after = dict(before, app_version_code=self.info["app_version_code"], sha256=sha)
                lifecycle["upgrade"] = self.save("upgrade.json", {
                    "before": before, "after": after, "instance_id": 2, "boot_id": boots[0]["id"]})
        self.acceptance["mumu_lifecycle"] = self.save("lifecycle.json", lifecycle)
        return scope

    def test_mumu_scope_is_bound_to_the_final_v311_identity(self):
        scope = self.single_guest_fixture()
        self.verify()
        self.assertEqual(31031, self.info["app_version_code"])
        self.assertEqual(31026, scope["upgrade_from"]["app_version_code"])
        self.assertEqual("5c2d185fd5cbe68bb22bcc504db634efdf9feb24c2a30843b8c513a6116c2448",
                         scope["upgrade_from"]["sha256"])
        self.assertEqual({"mumu-debug": "mumu-device-1-debug", "mumu-release": "mumu-device-1-release"},
                         scope["runtime"])
        self.assertEqual("0972f67d97f9b6302b67c5171283330c74114b4a", self.info["upstream_commit"])
        self.assertEqual(10, len(self.policy["runtime"]))
        gaps = [{"kind": "unqualified-target", "feature": feature}
                for feature in ("ZYG-003-device", "BOOT-006", "ORD-003", "ORD-004")]
        report = {"passed": False, "gaps": gaps}
        self.assertTrue(release.stable_history_passes(self.info, report, self.policy))
        self.assertFalse(report["passed"])
        self.assertEqual(4, len(report["gaps"]))
        for key, value in dict(product_version="0.1.0-rc.2", app_version_code=31032, source_dirty=True,
                               application_id="other", upstream_version="31.0", upstream_commit="0" * 40,
                               compat_version_code=31000).items():
            with self.subTest(key=key), mock.patch.dict(self.info, {key: value}):
                self.assertFalse(release.stable_history_passes(self.info, report, self.policy))
                with self.assertRaisesRegex(ValueError, "matrix"):
                    self.verify()
        for kind, feature in (("unqualified-target", "other"), ("deferred-feature", "ORD-004")):
            extra = {"passed": False, "gaps": gaps + [{"kind": kind, "feature": feature}]}
            self.assertFalse(release.stable_history_passes(self.info, extra, self.policy))
        del self.acceptance["runtime"]["mumu-debug"]
        with self.assertRaisesRegex(ValueError, "matrix"):
            self.verify()

    def test_mumu_runs_cannot_mix_guests_boots_or_installations(self):
        self.single_guest_fixture()
        runtime = self.acceptance["runtime"]
        debug = json.loads(release.read_evidence(runtime["mumu-debug"], self.root))
        for failure in ("permanent", "instance", "guest", "reuse", "expired", "order", "phase", "backend", "installed",
                        "restore", "vendor_root_disabled", "suite_passed", "uninstall_passed"):
            lifecycle = json.loads((self.root / "lifecycle.json").read_text())
            run = json.loads((self.root / "release-run.json").read_text())
            record = json.loads((self.root / "mumu-release.json").read_text())
            if failure == "permanent":
                lifecycle["instance_id"] = 1
            elif failure == "instance":
                run["instance_id"] = 3
            elif failure == "guest":
                record["guest"]["kernel"] = "other"
            elif failure == "reuse":
                run["boot_ids"][1] = record["boots"][1]["id"] = debug["boots"][1]["id"].upper()
            elif failure == "expired":
                record["boots"][1]["at"] = "2020-01-01T00:00:00+00:00"
            elif failure == "order":
                record["boots"][1]["at"] = record["boots"][2]["at"]
            elif failure == "phase":
                record["boots"][1]["phase"] = "setup"
            elif failure == "backend":
                run["backend"] = self.save("old.json", debug["artifact"]["build"])
            elif failure == "installed":
                run["installed_sha256"] = self.artifacts["debug"]["sha256"]
            elif failure == "restore":
                run["restored"]["data.qcow2"] = "0" * 64
            else:
                run[failure] = False
            lifecycle["runs"]["release"] = self.save("changed-run.json", run)
            self.acceptance["mumu_lifecycle"] = self.save("changed-lifecycle.json", lifecycle)
            runtime["mumu-release"] = self.save("changed-record.json", record)
            with self.subTest(failure=failure), self.assertRaisesRegex(ValueError, "MuMu"):
                self.verify()

    def test_mumu_upgrade_requires_public_bytes_and_retained_settings(self):
        self.single_guest_fixture()
        for part, key, value in (("before", "sha256", "f" * 64), ("before", "app_version_code", 31024),
                                 ("after", "certificate_sha256", "d" * 64), ("after", "uid", 10102),
                                 ("after", "channel", "stable"), ("both", "theme", "default"),
                                 ("after", "application_id", "other"), ("after", "sha256", "a" * 64)):
            lifecycle = json.loads((self.root / "lifecycle.json").read_text())
            upgrade = json.loads((self.root / "upgrade.json").read_text())
            for side in (("before", "after") if part == "both" else (part,)):
                upgrade[side][key] = value
            lifecycle["upgrade"] = self.save("changed-upgrade.json", upgrade)
            self.acceptance["mumu_lifecycle"] = self.save("changed-lifecycle.json", lifecycle)
            with self.subTest(part=part, key=key), self.assertRaisesRegex(ValueError, "MuMu upgrade"):
                self.verify()

    def test_single_guest_receipt_must_disclose_the_scope(self):
        scope = self.single_guest_fixture()
        apk, stub = self.root / "app.apk", self.root / "stub.apk"
        apk.write_bytes(b"manager")
        stub.write_bytes(b"loader")
        self.artifacts["release"]["sha256"] = release.baseline.sha256(apk)
        self.artifacts["stub_release"] = {"sha256": release.baseline.sha256(stub)}
        receipt = {"schema": "kitsune.release.v1", "source": self.info, "artifacts": self.artifacts,
                   "verified_at": datetime.datetime.now(datetime.timezone.utc).isoformat(),
                   "eligible_channels": ["beta", "stable"], "production_blockers": [],
                   "historical_gate": {"passed": False, "gaps": [
                       {"kind": "unqualified-target", "feature": "BOOT-006"}]}}
        for channel in ("beta", "stable"):
            with self.assertRaisesRegex(ValueError, "scope"):
                release.verify_receipt(receipt, self.info, apk, stub, channel)
        receipt["single_guest_milestone"] = scope
        (self.root / "docs").mkdir()
        (self.root / "updates").mkdir()
        self.save("docs/release-policy.json", self.policy)
        with mock.patch.object(release, "ROOT", self.root):
            for trust in ({}, {"default_channel": "beta"}, {"default_channel": "canary"}):
                self.save("updates/trust.json", trust)
                with self.subTest(trust=trust), self.assertRaisesRegex(ValueError, "unresolved"):
                    release.verify_receipt(receipt, self.info, apk, stub, "stable")
                release.verify_receipt(receipt, self.info, apk, stub, "beta")
            self.save("updates/trust.json", {"default_channel": "stable"})
            release.verify_receipt(receipt, self.info, apk, stub, "stable")
        receipt["single_guest_milestone"] = dict(scope, unverified_physical_features=[])
        with self.assertRaisesRegex(ValueError, "scope"):
            release.verify_receipt(receipt, self.info, apk, stub, "stable")

    def test_stable_candidate_needs_a_final_version_and_default(self):
        ledger = {"passed": True}
        stable = {"default_channel": "stable"}
        final = dict(self.info, product_version="0.1.0")
        self.assertTrue(release.stable_candidate(final, ledger, self.policy, stable))
        self.assertFalse(release.stable_candidate(self.info, ledger, self.policy, stable))
        self.assertFalse(release.stable_candidate(final, ledger, self.policy, {"default_channel": "beta"}))
        self.assertFalse(release.stable_candidate(final, {"passed": False}, self.policy, stable))

    def test_recovery_evidence_is_specific_to_the_production_certificate(self):
        policy = {"production_blockers": [], "signing_recovery": {"certificate_sha256": "1" * 64}}
        self.assertEqual([], release.production_blockers(policy, "1" * 64))
        self.assertTrue(release.production_blockers(policy, "2" * 64))
        self.assertTrue(release.production_blockers(policy, None))

    def test_skipped_ci_jobs_do_not_pass_product_gate(self):
        run = {"event": "pull_request", "conclusion": "success", "status": "completed",
               "path": ".github/workflows/build.yml", "head_sha": self.info["source_commit"], "html_url": "test"}
        jobs = {"total_count": 2, "jobs": [{"name": "Product gate", "conclusion": "success"},
                                          {"name": "Device tests", "conclusion": "skipped"}]}
        with mock.patch.object(release.subprocess, "check_output", side_effect=[json.dumps(run), json.dumps(jobs)]):
            with self.assertRaisesRegex(ValueError, "skipped"):
                release.verify_ci(1, self.info, "test/repository")

    def passing_jobs(self):
        policy = json.loads((release.ROOT / "docs/release-policy.json").read_text())
        names = policy["required_ci_jobs"]
        self.assertIn("Product gate", names)
        self.assertIn("Test API 23 (x86)", names)
        self.assertIn("Test API 37.0 google_apis_ps16k (x86_64)", names)
        self.assertIn("Test aosp_cf_x86_64_only_phone", names)
        jobs = [{"name": name.replace("23 (x86_64)", "23  (x86_64)"), "conclusion": "success"}
                for name in names]
        return {"total_count": len(jobs), "jobs": jobs}

    def test_successful_but_incomplete_ci_is_rejected(self):
        run = {"event": "pull_request", "conclusion": "success", "status": "completed",
               "path": ".github/workflows/build.yml", "head_sha": self.info["source_commit"]}
        for mode in ("only-gate", "missing-device", "duplicate"):
            jobs = self.passing_jobs()
            if mode == "only-gate":
                jobs["jobs"] = [j for j in jobs["jobs"] if j["name"] == "Product gate"]
            elif mode == "missing-device":
                jobs["jobs"] = [j for j in jobs["jobs"] if j["name"] != "Test API 23 (x86)"]
            else:
                jobs["jobs"].append(jobs["jobs"][0])
            jobs["total_count"] = len(jobs["jobs"])
            with self.subTest(mode=mode), mock.patch.object(
                release.subprocess, "check_output", side_effect=[json.dumps(run), json.dumps(jobs)]
            ), self.assertRaisesRegex(ValueError, "CI matrix jobs"):
                release.verify_ci(1, self.info, "test/repository")

    def test_ci_merge_must_match_candidate_tree(self):
        candidate = self.info["source_commit"]
        tested = "b" * 40
        run = {"event": "pull_request", "conclusion": "success", "status": "completed",
               "path": ".github/workflows/build.yml", "head_sha": candidate, "html_url": "test"}
        jobs = self.passing_jobs()
        artifacts = {"total_count": 1, "artifacts": [{"name": tested}]}
        for tree, parent in (("tree", candidate), ("newer-base-tree", candidate), ("tree", "other-head")):
            merge = {"parents": [{"sha": parent}], "tree": {"sha": tree}}
            responses = map(json.dumps, (run, jobs, artifacts, merge))
            with self.subTest(tree=tree, parent=parent), mock.patch.object(
                release.subprocess, "check_output", side_effect=responses
            ), mock.patch.object(release.baseline, "run", return_value="tree\n"):
                if tree == "tree" and parent == candidate:
                    self.assertEqual(release.verify_ci(1, self.info, "test/repository")["tested_sha"], tested)
                else:
                    with self.assertRaisesRegex(ValueError, "different source tree"):
                        release.verify_ci(1, self.info, "test/repository")


if __name__ == "__main__":
    unittest.main()
