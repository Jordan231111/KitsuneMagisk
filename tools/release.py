#!/usr/bin/env python3
"""Bind release eligibility to the tested source, APKs and retained evidence."""

from __future__ import annotations

import argparse
import datetime
import hashlib
import json
import os
from pathlib import Path
import re
import subprocess
import sys
import uuid

try:
    from tools import build_info, device_qualification, next_system_baseline as baseline, port_ledger
except ImportError:
    import build_info
    import device_qualification
    import next_system_baseline as baseline
    import port_ledger

ROOT = Path(__file__).resolve().parents[1]
MANIFEST = ROOT / "docs/next-system-pr16.json"
CHECKS = {"host", "clippy", "lint", "build-debug", "build-release"}
LOCKFILES = ("native/src/Cargo.lock", "tools/elf-cleaner/Cargo.lock", "tools/rustup-wrapper/Cargo.lock")


def read_evidence(entry: dict, directory: Path) -> bytes:
    if set(entry) != {"path", "sha256"} or not isinstance(entry["path"], str):
        raise ValueError("Evidence needs a relative path and SHA-256")
    relative = Path(entry["path"])
    file = (directory / relative).resolve()
    if relative.is_absolute() or not file.is_relative_to(directory.resolve()) or not file.is_file():
        raise ValueError("Evidence is missing or outside its directory")
    data = file.read_bytes()
    if hashlib.sha256(data).hexdigest() != entry["sha256"]:
        raise ValueError(f"Evidence bytes changed: {relative}")
    return data


def device_scope(info: dict, policy: dict, name: str) -> dict | None:
    scope = policy.get(name)
    if scope is None:
        return None
    fields = {"application_id", "product_version", "app_version_code",
              "upstream_version", "upstream_commit", "compat_version_code"}
    if name == "disposable_emulator_milestone":
        fields.add("protocol_version")
    if set(scope["identity"]) != fields:
        raise ValueError(f"Incomplete release identity for {name}")
    if info.get("source_dirty") is False and all(info.get(k) == scope["identity"][k] for k in fields):
        return scope
    return None


def single_guest_milestone(info: dict, policy: dict) -> dict | None:
    return device_scope(info, policy, "single_guest_milestone")


def disposable_scope(info: dict, policy: dict) -> dict | None:
    return device_scope(info, policy, "disposable_emulator_milestone")


def verify_single_guest(records: dict, lifecycle: dict, directory: Path, artifacts: dict, scope: dict) -> None:
    """Join the two installed builds and the public RC upgrade to one disposable guest."""
    instance = lifecycle.get("instance_id")
    if type(instance) is not int or instance < 2 or lifecycle.get("disposable") is not True:
        raise ValueError("A disposable MuMu instance is required")
    guest = records["release"]["guest"]
    if (guest != records["debug"]["guest"] or not guest.get("fingerprint") or not guest.get("kernel")):
        raise ValueError("MuMu guest identity differs between builds or is incomplete")
    seen = set()
    original = lifecycle["original"]
    if (set(original) != {"system.qcow2", "data.qcow2", "setting/vm.json"} or
            any(not re.fullmatch(r"[a-f0-9]{64}", value) for value in original.values())):
        raise ValueError("Missing MuMu disk and settings digests")
    for variant, record in records.items():
        # The launch log joins each CLI instance to the boot ID observed over ADB.
        actual = json.loads(read_evidence(lifecycle["runs"][variant], directory))
        boots = record["boots"]
        if (actual.get("instance_id") != instance or
                actual.get("boot_ids") != [boot["id"] for boot in boots]):
            raise ValueError(f"MuMu launch history differs from the {variant} record")
        validate_boot_times(boots, "MuMu")
        for boot in boots:
            boot_id = uuid.UUID(boot["id"])
            if boot_id in seen or not boot_id.int:
                raise ValueError("MuMu boot IDs must be distinct across builds")
            seen.add(boot_id)
        if (actual.get("installed_sha256") != artifacts[variant]["sha256"] or
                json.loads(read_evidence(actual["backend"], directory)) != record["artifact"]["build"]):
            raise ValueError(f"Installed MuMu manager or backend differs from {variant}")
        if (actual.get("suite_passed") is not True or actual.get("uninstall_passed") is not True or
                actual.get("vendor_root_disabled") is not True):
            raise ValueError(f"Incomplete MuMu lifecycle for {variant}")
        if actual.get("restored") != original:
            raise ValueError(f"MuMu baseline was not restored after {variant}")

    verify_upgrade(records["release"], lifecycle, directory, artifacts, scope, instance)


def verify_upgrade(record: dict, lifecycle: dict, directory: Path, artifacts: dict,
                   scope: dict, instance: int) -> None:
    upgrade = json.loads(read_evidence(lifecycle["upgrade"], directory))
    before, after = upgrade["before"], upgrade["after"]
    if (upgrade.get("instance_id") != instance or
            upgrade.get("boot_id") != record["boots"][0]["id"] or
            before.get("app_version_code") != scope["upgrade_from"]["app_version_code"] or
            before.get("sha256") != scope["upgrade_from"]["sha256"] or
            after.get("app_version_code") != scope["identity"]["app_version_code"] or
            after.get("sha256") != artifacts["release"]["sha256"]):
        raise ValueError("MuMu upgrade must start from the pinned public manager and install the candidate")
    for state in (before, after):
        if (state.get("application_id") != scope["identity"]["application_id"] or
                state.get("certificate_sha256") != artifacts["release"]["certificate_sha256"] or
                type(state.get("uid")) is not int or state["uid"] < 10000 or
                state["uid"] != before["uid"] or state.get("channel") != "beta" or
                state.get("theme") != "FRAXURE"):
            raise ValueError("MuMu upgrade did not preserve the signer, package, UID and saved preferences")


# Compare the installer-owned system paths and stock controls after a real
# uninstall and cold boot. Userdata may legitimately change between boots.
SYSTEM_PATHS = {
    "/system/etc/init/magisk", "/system/etc/init/magisk.rc", "/system/etc/init/hw/magisk.rc",
    "/system/etc/init/00-kitsune-magisk-rescue.rc", "/system/etc/init/hw/00-kitsune-magisk-rescue.rc",
    "/system/etc/init/.kitsune-system-mode-rescue", "/system/etc/init/hw/.kitsune-system-mode-rescue",
    "/system/bin/magisk",
}
STOCK_CONTROLS = {"/system/bin/su", "/system/xbin/su", "/system/etc/selinux/plat_sepolicy.cil"}


def verify_disposable_guests(records: dict, lifecycle: dict, directory: Path,
                             artifacts: dict, scope: dict) -> None:
    instances = set()
    seen = set()
    for variant in ("debug", "release"):
        record = records[scope["runtime"]["mumu-" + variant]]
        run = json.loads(read_evidence(lifecycle["runs"][variant], directory))
        instance = run["instance_id"]
        if (type(instance) is not int or instance < 2 or instance in instances
                or run.get("disposable") is not True):
            raise ValueError("Use a separate disposable MuMu instance for each variant")
        instances.add(instance)
        if (record["artifact"]["build"]["variant"] != variant or
                run.get("installed_sha256") != artifacts[variant]["sha256"] or
                json.loads(read_evidence(run["backend"], directory)) != record["artifact"]["build"]):
            raise ValueError("MuMu manager and backend must match the candidate")
        for key in ("suite_passed", "vendor_root_disabled", "uninstall_passed", "instance_deleted"):
            if run.get(key) is not True:
                raise ValueError(f"Missing MuMu evidence for {variant}/{key}")
        launches = run["launches"]
        if [item["boot_id"] for item in launches] != [boot["id"] for boot in record["boots"]]:
            raise ValueError("MuMu launch history does not match the runtime record")
        for item in launches:
            if (item["instance_id"] != instance or item["vendor_root"] is not False or
                    item["adb_port"] not in (26624 + 32 * instance, 26625 + 32 * instance)):
                raise ValueError("MuMu CLI identity or vendor root state changed")
        before, after = [json.loads(read_evidence(run[phase], directory)) for phase in ("before", "after")]
        if (before["state"] != after["state"] or before["instance_id"] != instance or
                after["instance_id"] != instance or
                any(item.get("runtime_absent") is not True for item in (before, after))):
            raise ValueError("MuMu uninstall did not restore the stock state")
        state = before["state"]
        files = state["files"]
        if (state["fingerprint"] != record["guest"]["fingerprint"] or
                state["settings"].get("systemFilePermissionType") != 1 or
                state["settings"].get("vmRootEnable") is not True or
                any(files.get(f) != "absent" for f in SYSTEM_PATHS) or
                any(not re.fullmatch(r"[0-9a-f]{64}", files.get(f, "")) for f in STOCK_CONTROLS)):
            raise ValueError("Missing stock system-path evidence")
        for item in [before, *launches, after]:
            boot = uuid.UUID(item["boot_id"])
            if not boot.int or boot in seen:
                raise ValueError("MuMu stock and installed boots must be distinct")
            seen.add(boot)
        if variant == "release":
            verify_upgrade(record, lifecycle, directory, artifacts, scope, instance)


def verify_acceptance(acceptance: dict, directory: Path, info: dict,
                      artifacts: dict, policy: dict) -> None:
    if acceptance.get("schema") != 1 or acceptance.get("source_commit") != info["source_commit"]:
        raise ValueError("Acceptance must identify this exact source commit")
    checks = acceptance.get("checks", {})
    if set(checks) != CHECKS:
        raise ValueError("Candidate build, host, Clippy and lint results are required")
    for name, result in checks.items():
        if type(result.get("exit_code")) is not int or result["exit_code"] != 0 or not result.get("command"):
            raise ValueError(f"Candidate check failed or was not run: {name}")
        if not read_evidence(result["log"], directory).strip():
            raise ValueError(f"Candidate check has no output: {name}")
    scope = single_guest_milestone(info, policy)
    disposable = disposable_scope(info, policy)
    matrix = policy["runtime"]
    if scope:
        matrix = {name: matrix[target] for name, target in scope["runtime"].items()}
        if len(matrix) != 2 or {row["variant"] for row in matrix.values()} != {"debug", "release"}:
            raise ValueError("Single-guest qualification needs both MuMu variants")
    runtime = acceptance.get("runtime", {})
    if set(runtime) != set(matrix):
        raise ValueError("Runtime results do not cover the candidate matrix")
    records = {}
    boot_ids = set()
    for name, entry in runtime.items():
        record = json.loads(read_evidence(entry, directory))
        expected = matrix[name]
        variant = expected["variant"]
        records[variant if scope else name] = record
        if record.get("schema") != device_qualification.SCHEMA:
            raise ValueError(f"Invalid runtime record: {name}")
        if (record["artifact"]["sha256"] != artifacts[variant]["sha256"] or
                record["artifact"]["build"] != build_info.variant_info(info, variant)):
            raise ValueError(f"Runtime record tested different bytes: {name}")
        for field, value in expected["guest"].items():
            if record["guest"].get(field) != value:
                raise ValueError(f"Runtime target differs from the release matrix: {name}/{field}")
        boots = record["boots"]
        if (len(boots) < expected["cold_boots"] or len({b["id"] for b in boots}) != len(boots)
                or boots[0]["phase"] != "setup" or boots[-1]["phase"] != "accepted"):
            raise ValueError(f"Runtime record lacks accepted distinct cold boots: {name}")
        for boot in boots:
            boot_id = uuid.UUID(boot["id"])
            if disposable and (not boot_id.int or boot_id in boot_ids):
                raise ValueError(f"Reused or empty runtime boot ID: {name}")
            boot_ids.add(boot_id)
        if disposable:
            if not record["guest"].get("kernel") or not record["guest"].get("fingerprint"):
                raise ValueError(f"Missing guest identity: {name}")
            validate_boot_times(boots, name)
    lifecycle = json.loads(read_evidence(acceptance["mumu_lifecycle"], directory))
    if (lifecycle.get("source_commit") != info["source_commit"] or
            lifecycle.get("apk_sha256") != artifacts["release"]["sha256"]):
        raise ValueError("MuMu lifecycle tested different source or release APK bytes")
    required = ("suite_passed", "upgrade_preserved_data", "vendor_root_disabled", "uninstall_passed")
    if not disposable:
        required += ("original_disks_restored", "original_settings_restored")
    missing = [key for key in required if lifecycle.get(key) is not True]
    if missing:
        raise ValueError("MuMu lifecycle is missing passing evidence for " + ", ".join(missing))
    if scope:
        verify_single_guest(records, lifecycle, directory, artifacts, scope)
    elif disposable:
        verify_disposable_guests(records, lifecycle, directory, artifacts, disposable)


def validate_boot_times(boots: list, target: str) -> None:
    now = datetime.datetime.now(datetime.timezone.utc)
    previous = None
    if any(boot["phase"] != "cold-boot" for boot in boots[1:-1]):
        raise ValueError(f"Expected intermediate cold boots for {target}")
    for boot in boots:
        at = datetime.datetime.fromisoformat(boot["at"])
        if at.tzinfo is None or not datetime.timedelta(0) <= now - at <= datetime.timedelta(days=7):
            raise ValueError(f"{target} results must be collected within seven days")
        if previous is not None and at <= previous:
            raise ValueError(f"{target} cold boots are out of order")
        previous = at


def verify_audits(acceptance: dict, directory: Path, root: Path = ROOT) -> None:
    audits = acceptance.get("audits", {})
    if set(audits) != set(LOCKFILES):
        raise ValueError("Every owned Rust lockfile needs an advisory audit")
    for lockfile, entry in audits.items():
        if entry["lock_sha256"] != baseline.sha256(root / lockfile):
            raise ValueError(f"Dependency audit predates the lockfile: {lockfile}")
        report = json.loads(read_evidence(entry["report"], directory))
        vulnerabilities = report["vulnerabilities"]
        findings = vulnerabilities["list"]
        if (type(vulnerabilities["count"]) is not int or vulnerabilities["count"] != len(findings)
                or vulnerabilities["found"] is not bool(findings)):
            raise ValueError("Inconsistent dependency audit")
        if findings:
            raise ValueError(f"Security advisory in {lockfile}")
        if any(report.get("warnings", {}).values()):
            raise ValueError(f"Unreviewed dependency warning in {lockfile}")
        checked = datetime.datetime.fromisoformat(entry["checked_at"])
        age = datetime.datetime.now(datetime.timezone.utc) - checked
        if not datetime.timedelta(0) <= age <= datetime.timedelta(days=7):
            raise ValueError("Dependency advisories must be rechecked within seven days")


def verify_ci(run_id: int, info: dict, repository: str) -> dict:
    def get(endpoint: str) -> dict:
        return json.loads(subprocess.check_output(["gh", "api", f"repos/{repository}/{endpoint}"],
                                                 cwd=ROOT, text=True))
    run = get(f"actions/runs/{run_id}")
    if run["event"] != "pull_request" or run["conclusion"] != "success" or run["status"] != "completed":
        raise ValueError("A completed passing pull-request matrix is required")
    if run["path"] != ".github/workflows/build.yml":
        raise ValueError("CI result is not the product build workflow")
    jobs = get(f"actions/runs/{run_id}/jobs?per_page=100")
    if jobs["total_count"] != len(jobs["jobs"]) or not jobs["jobs"]:
        raise ValueError("Incomplete CI job list")
    if any(job["conclusion"] != "success" for job in jobs["jobs"]):
        raise ValueError("The complete CI matrix must pass without skipped jobs")
    # GitHub leaves two spaces when matrix.type is empty. Preserve API,
    # architecture and image type while normalizing that display whitespace.
    names = [" ".join(job["name"].split()) for job in jobs["jobs"]]
    required = json.loads((ROOT / "docs/release-policy.json").read_text())["required_ci_jobs"]
    if not required or len(set(required)) != len(required) or "Product gate" not in required:
        raise ValueError("Invalid release CI matrix")
    missing = sorted(set(required) - set(names))
    if missing or len(set(names)) != len(names):
        raise ValueError(f"Incomplete or duplicate CI matrix jobs. Missing: {missing}")
    # For pull requests head_sha names the contributor's head. Checkout and
    # the APK artifact use github.sha, which can include newer base changes.
    artifacts = get(f"actions/runs/{run_id}/artifacts?per_page=100")
    builds = [a["name"] for a in artifacts["artifacts"] if re.fullmatch(r"[0-9a-f]{40}", a["name"])]
    if artifacts["total_count"] != len(artifacts["artifacts"]) or len(builds) != 1:
        raise ValueError("Cannot identify the exact CI build artifact")
    tested_sha = builds[0]
    candidate = info["source_commit"]
    if run["head_sha"] not in (candidate, tested_sha):
        raise ValueError("CI did not test the candidate source")
    if tested_sha != candidate:
        tested = get(f"git/commits/{tested_sha}")
        if (candidate not in {p["sha"] for p in tested["parents"]} or
                tested["tree"]["sha"] != baseline.run(("git", "rev-parse", f"{candidate}^{{tree}}")).strip()):
            raise ValueError("CI tested a different source tree")
    return {"url": run["html_url"], "head_sha": run["head_sha"], "tested_sha": tested_sha,
            "jobs": [{"name": j["name"], "conclusion": j["conclusion"]} for j in jobs["jobs"]]}


def stable_history_passes(info: dict, ledger: dict, policy: dict) -> bool:
    if ledger.get("passed") is True:
        return not ledger.get("gaps")
    scope = disposable_scope(info, policy) or single_guest_milestone(info, policy)
    if scope is None:
        scope = policy.get("simulated_device_milestone", {})
        if not scope or scope["app_version_code"] != info.get("app_version_code"):
            return False
    # These physical support claims stay open in the complete historical ledger.
    gaps = ledger.get("gaps", [])
    return bool(gaps) and all(gap.get("kind") == "unqualified-target"
                              and gap.get("feature") in scope["unverified_physical_features"]
                              for gap in gaps)


def stable_candidate(info: dict, ledger: dict, policy: dict, trust: dict) -> bool:
    return (trust.get("default_channel") == "stable"
            and re.fullmatch(r"\d+\.\d+\.\d+", info["product_version"]) is not None
            and stable_history_passes(info, ledger, policy))


def production_blockers(policy: dict, certificate_sha256: str | None) -> list[str]:
    issues = list(policy["production_blockers"])
    if (not certificate_sha256 or
            policy.get("signing_recovery", {}).get("certificate_sha256") != certificate_sha256):
        recovery_issue = "https://github.com/Jordan231111/KitsuneMagisk/issues/41"
        if recovery_issue not in issues:
            issues.append(recovery_issue)
    return issues


def verify_receipt(receipt: dict, info: dict, apk: Path, stub: Path, channel: str) -> None:
    if (receipt.get("schema") != "kitsune.release.v1" or receipt.get("source") != info
            or info["source_dirty"] is not False):
        raise ValueError("Release receipt does not match the clean candidate source")
    if channel not in receipt.get("eligible_channels", []):
        raise ValueError(f"Candidate is not qualified for {channel}")
    policy = json.loads((ROOT / "docs/release-policy.json").read_text())
    if (receipt.get("single_guest_milestone") != single_guest_milestone(info, policy)
            or receipt.get("disposable_emulator_milestone") != disposable_scope(info, policy)):
        raise ValueError("Release receipt differs from the approved device scope")
    if channel == "stable":
        trust = json.loads((ROOT / "updates/trust.json").read_text())
        if (receipt.get("production_blockers") or
                production_blockers(policy, receipt["artifacts"]["release"].get("certificate_sha256")) or
                not stable_candidate(info, receipt.get("historical_gate", {}), policy, trust)):
            raise ValueError("Stable promotion still has unresolved gates")
    for name, path in (("release", apk), ("stub_release", stub)):
        if baseline.sha256(path) != receipt["artifacts"][name]["sha256"]:
            raise ValueError("Publication bytes differ from the tested candidate")
    checked = datetime.datetime.fromisoformat(receipt["verified_at"])
    age = datetime.datetime.now(datetime.timezone.utc) - checked
    if not datetime.timedelta(0) <= age <= datetime.timedelta(days=7):
        raise ValueError("Release qualification must be refreshed within seven days")


def candidate(args) -> None:
    """Build and inspect the APK pair on the signing machine, without publishing."""
    profile = os.environ.get("ANDROID_SIGNING_PROFILE")
    if not profile:
        raise ValueError("Set ANDROID_SIGNING_PROFILE to the external Android signing profile")
    path = Path(profile).expanduser().resolve(strict=True)
    if path.suffix.lower() != ".json":
        raise ValueError("The signing machine requires the production JSON profile")
    info = build_info.identity()
    if info["source_dirty"]:
        raise ValueError("Use the clean source revision tested by the pull request")
    manifest = baseline.read_manifest(MANIFEST)
    baseline.verify_source(ROOT, manifest)
    trust = json.loads((ROOT / "updates/trust.json").read_text())
    ci = verify_ci(args.ci_run, info, trust["repository"])
    build_info.signing_profile(path)
    for flags in ([], ["-r", "-c", str(path)]):
        if build_info.identity() != info:
            raise ValueError("Checkout changed before candidate build")
        subprocess.run([sys.executable, str(ROOT / "build.py"), *flags, "all"],
                       check=True, cwd=ROOT)
    output = ROOT / "out"
    artifacts = baseline.verify_artifacts(ROOT, output, manifest,
                                          baseline.find_build_tool("aapt", None),
                                          baseline.find_build_tool("apksigner", None))
    if artifacts["release"]["certificate_sha256"] != trust["certificate_sha256"]:
        raise ValueError("Candidate signer differs from the production certificate")
    if build_info.identity() != info:
        raise ValueError("Checkout changed during candidate build")
    inventory(argparse.Namespace(output=output / "rust-sbom.cdx.json"))
    # A build summary has no channel eligibility and cannot serve as a release receipt.
    summary = {
        "schema": "kitsune.candidate-build.v1", "source": info, "ci": ci,
        "certificate_sha256": trust["certificate_sha256"],
        "sha256": {Path(a["path"]).name: a["sha256"] for a in artifacts.values()
                   if isinstance(a, dict) and "path" in a},
    }
    build_info.write_if_changed(output / "candidate-build.json", json.dumps(summary, indent=2) + "\n")
    print(f"Verified {info['version_name']} manager and embedded stub. "
          "Outputs in out/. Signed-device qualification is still required.")


def verify(args) -> None:
    info = build_info.identity()
    if info["source_dirty"]:
        raise ValueError("Commit the reviewed source before qualifying release bytes")
    manifest = baseline.read_manifest(MANIFEST)
    source = baseline.verify_source(ROOT, manifest)
    artifacts = baseline.verify_artifacts(ROOT, args.artifacts, manifest,
                                         baseline.find_build_tool("aapt", None),
                                         baseline.find_build_tool("apksigner", None))
    trust = json.loads((ROOT / "updates/trust.json").read_text())
    if artifacts["release"]["certificate_sha256"] != trust["certificate_sha256"]:
        raise ValueError("Distribution requires the production certificate")
    acceptance = json.loads(args.acceptance.read_text())
    policy = json.loads((ROOT / "docs/release-policy.json").read_text())
    verify_acceptance(acceptance, args.acceptance.parent, info, artifacts, policy)
    verify_audits(acceptance, args.acceptance.parent)
    ci = verify_ci(acceptance["ci_run"], info, trust["repository"])
    ledger = port_ledger.audit(ROOT, port_ledger.read_json(ROOT / "docs/port-ledger.json"), release=True)
    blockers = production_blockers(policy, artifacts["release"]["certificate_sha256"])
    eligible = ["beta", "canary"]
    if not blockers and stable_candidate(info, ledger, policy, trust):
        eligible.append("stable")
    # The public receipt identifies each tested APK by filename and digest.
    for artifact in artifacts.values():
        if isinstance(artifact, dict) and "path" in artifact:
            artifact["path"] = Path(artifact["path"]).name
    report = {"schema": "kitsune.release.v1", "source": info, "artifacts": artifacts,
              "verified_at": datetime.datetime.now(datetime.timezone.utc).isoformat(),
              "acceptance_sha256": baseline.sha256(args.acceptance), "ci": ci,
              "source_contract": source, "historical_gate": {k: v for k, v in ledger.items() if k != "history"},
              "production_blockers": blockers, "eligible_channels": eligible}
    scope = policy.get("simulated_device_milestone")
    if scope and scope["app_version_code"] == info["app_version_code"]:
        report["simulated_device_milestone"] = scope
    if disposable := disposable_scope(info, policy):
        report["disposable_emulator_milestone"] = disposable
    if guest_scope := single_guest_milestone(info, policy):
        report["single_guest_milestone"] = guest_scope
    args.output.parent.mkdir(parents=True, exist_ok=True)
    build_info.write_if_changed(args.output, json.dumps(report, indent=2) + "\n")
    print(f"Qualified {info['release_tag']} for {', '.join(eligible)}; receipt: {args.output}")


def inventory(args) -> None:
    info = build_info.identity()
    components = {}
    for lock in LOCKFILES:
        manifest = ROOT / lock.replace("Cargo.lock", "Cargo.toml")
        raw = subprocess.check_output(
            [sys.executable, str(ROOT / "scripts/env.py"), "cargo", "metadata", "--locked",
             "--format-version", "1", "--manifest-path", str(manifest)],
            cwd=ROOT,
        )
        for package in json.loads(raw)["packages"]:
            reference = f"pkg:cargo/{package['name']}@{package['version']}"
            component = {"type": "library", "bom-ref": reference,
                         "name": package["name"], "version": package["version"]}
            if package["source"] and package["source"].startswith("registry+"):
                component["purl"] = reference
            elif package["source"]:
                component["externalReferences"] = [{"type": "vcs", "url": package["source"].removeprefix("git+")}]
            if package["license"]:
                component["licenses"] = [{"expression": package["license"]}]
            components[reference] = component
    report = {"bomFormat": "CycloneDX", "specVersion": "1.6", "version": 1,
              "metadata": {"component": {"type": "application", "name": info["product_name"],
                                         "version": info["version_name"]},
                           "properties": [{"name": "kitsune:source", "value": info["source_commit"]},
                                          {"name": "kitsune:scope", "value": "Rust workspaces and build tools"}]},
              "components": [components[k] for k in sorted(components)]}
    args.output.parent.mkdir(parents=True, exist_ok=True)
    args.output.write_text(json.dumps(report, indent=2) + "\n")
    print(f"Wrote {len(components)} Rust components to {args.output}")


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest="command", required=True)
    prepare = commands.add_parser("candidate", help="build and inspect the production-signed candidate")
    prepare.add_argument("--ci-run", required=True, type=int)
    prepare.set_defaults(run=candidate)
    check = commands.add_parser("verify")
    check.add_argument("--acceptance", type=Path, required=True)
    check.add_argument("--artifacts", type=Path, default=ROOT / "out")
    check.add_argument("--output", type=Path, default=ROOT / "out/release-info.json")
    check.set_defaults(run=verify)
    sbom = commands.add_parser("inventory")
    sbom.add_argument("--output", type=Path, default=ROOT / "out/rust-sbom.cdx.json")
    sbom.set_defaults(run=inventory)
    args = parser.parse_args()
    args.run(args)


if __name__ == "__main__":
    main()
