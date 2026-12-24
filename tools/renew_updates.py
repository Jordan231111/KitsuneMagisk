#!/usr/bin/env python3
"""Check or renew existing signed update channels from a trusted publisher host."""

import argparse
from contextlib import contextmanager
from datetime import datetime
import errno
import hashlib
import os
from pathlib import Path
import re
import subprocess
import tempfile
import time

try:
    from tools import update_service as update
except ImportError:
    import update_service as update

FEED_REF = "refs/heads/update-feed"
DAY = 86400


def git(repo, *args, data=None, env=None):
    return subprocess.run(["git", "-C", str(repo), *args], input=data, env=env,
                          check=True, stdout=subprocess.PIPE).stdout


def revision(repo, *args):
    return git(repo, *args).decode("ascii").strip()


@contextmanager
def publisher_lock(repo):
    # A persistent bare clone remembers the latest verified head, even between cron runs.
    if revision(repo, "rev-parse", "--is-bare-repository") != "true" or (
            revision(repo, "rev-parse", "--is-shallow-repository") != "false"):
        raise ValueError("Use a dedicated full bare clone of update-feed")
    with (repo / "kitsune-renew.lock").open("ab") as lock:
        try:
            if os.name == "nt":
                import msvcrt
                # Always lock byte zero, even if the file already contains data.
                lock.seek(0)
                msvcrt.locking(lock.fileno(), msvcrt.LK_NBLCK, 1)
            else:
                import fcntl
                fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
        except OSError as exc:
            if exc.errno not in (errno.EACCES, errno.EAGAIN, errno.EDEADLK):
                raise
            raise ValueError("Another renewal is using this publisher clone") from exc
        # Closing the file releases either lock, including on exceptions.
        yield


def feed_path(trust, channel):
    directory = f'v1/{trust["application_id"]}/{trust["certificate_sha256"]}/'
    if trust["metadata_base"] != f'https://raw.githubusercontent.com/{trust["repository"]}/update-feed/{directory}':
        raise ValueError("Renewal requires the current package and signer-specific feed namespace")
    return directory + channel + ".json"


def history(repo, tip, channel, trust, now, identities):
    path = feed_path(trust, channel)
    commits = revision(repo, "rev-list", "--full-history", "--reverse", "--topo-order", tip, "--", path).splitlines()
    previous = previous_commit = previous_blob = previous_payload = None
    first_issued = None
    for commit in commits:
        if previous_commit:
            git(repo, "merge-base", "--is-ancestor", previous_commit, commit)
        previous_commit = commit
        entry = git(repo, "ls-tree", "-z", commit, "--", path)
        if not entry.startswith(b"100644 blob "):
            raise ValueError(f"{channel} was withdrawn or has an unexpected Git entry at {commit}")
        blob = entry.split(b"\t")[0].split()[-1].decode("ascii")
        if blob == previous_blob:
            continue
        if int(revision(repo, "cat-file", "-s", blob)) > update.MAX_METADATA:
            raise ValueError(f"{channel} envelope exceeds the size limit")
        raw = git(repo, "cat-file", "blob", blob)
        current = update.verify_envelope(raw, trust, channel=channel, now=now, historical=True)
        if current["source_dirty"] or current["issued_at"] > now + 300:
            raise ValueError(f"{channel} has a dirty or future-dated publication")
        code = current["app_version_code"]
        identity = update.artifact_identity(current)
        if identities.setdefault(code, identity) != identity:
            raise ValueError(f"Different releases claim Android code {code}")
        payload_bytes = update.strict_json(raw)["payload"]
        if previous and (current["sequence"] < previous["sequence"] or code < previous["app_version_code"]
                         or current["issued_at"] < previous["issued_at"] or
                         (current["sequence"] == previous["sequence"] and payload_bytes != previous_payload)):
            raise ValueError(f"{channel} history contains a rollback or repeated sequence")
        if previous is None or code != previous["app_version_code"]:
            first_issued = current["issued_at"]
        previous, previous_blob, previous_payload = current, blob, payload_bytes
    return (previous, first_issued, raw) if previous is not None else None


def check_qualification(metadata, receipt, first_issued, published_at):
    source = receipt["source"]
    channels = receipt.get("eligible_channels")
    if (receipt.get("schema") != "kitsune.release.v1" or not isinstance(channels, list)
            or len(channels) != len(set(channels)) or not set(channels) <= update.CHANNELS
            or metadata["channel"] not in channels
            or source["release_tag"] != metadata["tag"]):
        raise ValueError("Archived receipt does not authorize this release and channel")
    update.verify_published_build(update.build_info.variant_info(source, "release"), metadata)
    checked = datetime.fromisoformat(receipt["verified_at"])
    published = datetime.fromisoformat(published_at.replace("Z", "+00:00"))
    if (checked.tzinfo is None or published.tzinfo is None
            or not -1 < first_issued - checked.timestamp() <= 7 * DAY
            or not -1 < (published - checked).total_seconds() <= 7 * DAY):
        raise ValueError("Immutable release publication was outside its initial qualification window")
    for name, kind in (("release", "manager"), ("stub_release", "stub")):
        artifact = receipt["artifacts"][name]
        if (artifact["sha256"] != metadata[kind]["sha256"] or
                artifact["certificate_sha256"] != metadata["certificate_sha256"]):
            raise ValueError(f"Archived qualification disagrees with the signed {kind}")


def check_artifacts(metadata, first_issued, trust, verified):
    tag = metadata["tag"]
    # Release eligibility depends on the channel, even when the APKs are shared.
    release = update.published_release(metadata, trust)
    if tag in verified:
        receipt, identity = verified[tag]
        if identity != update.artifact_identity(metadata):
            raise ValueError("Channels disagree about the same immutable release")
        check_qualification(metadata, receipt, first_issued, release["published_at"])
        return
    names = [a["name"] for a in release["assets"]]
    if (release.get("tag_name") != tag or names.count("release-info.json") != 1 or
            len(names) != len(set(names))):
        raise ValueError("Immutable release must have one unambiguous qualification receipt")
    asset = next(a for a in release["assets"] if a["name"] == "release-info.json")
    url = f'https://github.com/{trust["repository"]}/releases/download/{tag}/release-info.json'
    raw = update.fetch(url, update.MAX_METADATA)
    if len(raw) != asset.get("size") or asset.get("digest") != "sha256:" + hashlib.sha256(raw).hexdigest():
        raise ValueError("Qualification receipt differs from the immutable release asset")
    receipt = update.strict_json(raw)
    check_qualification(metadata, receipt, first_issued, release["published_at"])
    debug = receipt["artifacts"]["debug"]["sha256"] if "app-debug.apk" in names else None
    with tempfile.TemporaryDirectory(prefix="kitsune-verify-release-") as tmp:
        update.inspect_published(release, metadata, trust, Path(tmp), debug)
    verified[tag] = (receipt, update.artifact_identity(metadata))


def renewed(metadata, now, days):
    result = dict(metadata, sequence=metadata["sequence"] + 1, issued_at=now, expires_at=now + days * DAY)
    return result


def publish(repo, remote, base, outputs):
    # Construct a single direct child without checking out files or sharing an index.
    with tempfile.TemporaryDirectory(prefix="kitsune-feed-index-") as tmp:
        env = dict(os.environ, GIT_INDEX_FILE=str(Path(tmp) / "index"))
        git(repo, "read-tree", base, env=env)
        for path, raw in outputs.items():
            blob = git(repo, "hash-object", "-w", "--stdin", data=raw).decode().strip()
            git(repo, "update-index", "--cacheinfo", f"100644,{blob},{path}", env=env)
        tree = git(repo, "write-tree", env=env).decode().strip()
        commit = revision(repo, "commit-tree", tree, "-p", base, "-m", "Renew existing signed update channels")
    # The lease also rejects branch deletion or a rewind during verification.
    git(repo, "push", f"--force-with-lease={FEED_REF}:{base}", remote, f"{commit}:{FEED_REF}")
    return commit


def confirm_publication(commit, trust, changes):
    deadline = time.monotonic() + 360
    pending = dict(changes)
    while pending:
        for channel, (old, new) in list(pending.items()):
            try:
                public = update.fetch(trust["metadata_base"] + channel + ".json", update.MAX_METADATA)
            except OSError:
                continue
            if public == new:
                del pending[channel]
            elif public != old:
                raise ValueError(f"Pushed {commit}, but public {channel} contains an unexpected envelope")
        if pending:
            remaining = deadline - time.monotonic()
            if remaining <= 0:
                raise ValueError(f"Pushed {commit}; public read-back still pending for {sorted(pending)}")
            time.sleep(min(15, remaining))


def run(args, trust):
    if not 0 < args.renew_before_days < args.days <= 30:
        raise ValueError("Require 0 < renew-before-days < days <= 30")
    if args.publish and (not args.config or args.config.suffix.lower() != ".json"):
        raise ValueError("Publishing requires a private external Android signing profile")
    repo = args.feed.resolve(strict=True)
    remote = f'https://github.com/{trust["repository"]}.git'
    selected = set(args.channel or update.CHANNELS)
    with publisher_lock(repo):
        anchor = revision(repo, "rev-parse", FEED_REF)
        git(repo, "fetch", "--no-tags", "--refmap=", remote, FEED_REF)
        base = revision(repo, "rev-parse", "FETCH_HEAD")
        git(repo, "merge-base", "--is-ancestor", anchor, base)
        if args.anchor:
            if not re.fullmatch(r"[0-9a-f]{40}", args.anchor):
                raise ValueError("The trusted feed anchor must be a full commit ID")
            git(repo, "merge-base", "--is-ancestor", args.anchor, base)
        now = int(time.time())
        identities, verified, due = {}, {}, {}
        active = 0
        for channel in sorted(selected):
            state = history(repo, base, channel, trust, now, identities)
            if state is None:
                if args.channel:
                    raise ValueError(f"{channel} has never been published for this signer")
                continue
            metadata, first_issued, raw = state
            if update.fetch(trust["metadata_base"] + channel + ".json", update.MAX_METADATA) != raw:
                raise ValueError(f"Public {channel} envelope differs from the fetched Git head")
            check_artifacts(metadata, first_issued, trust, verified)
            active += 1
            remaining = metadata["expires_at"] - now
            if remaining <= args.renew_before_days * DAY:
                if now < metadata["issued_at"]:
                    raise ValueError("Publisher clock precedes the current issuance")
                due[channel] = (renewed(metadata, now, args.days), raw)
            print(f'{channel} {metadata["tag"]} sequence {metadata["sequence"]}: '
                  f'{"due" if channel in due else "current"} (expires {metadata["expires_at"]})')
        if not active:
            raise ValueError("No published channel in the current signer namespace")
        git(repo, "update-ref", FEED_REF, base, anchor)
        if not due or not args.publish:
            return
        # Verify every new envelope before allowing the first remote write.
        outputs, changes = {}, {}
        for channel, (payload, old) in due.items():
            update.validate_payload(payload, trust, channel=channel, now=now)
            signed = update.envelope(payload, args.config, trust)
            if update.verify_envelope(signed, trust, channel=channel, now=now) != payload:
                raise ValueError("Renewed envelope differs from the approved payload")
            outputs[feed_path(trust, channel)] = signed
            changes[channel] = old, signed
        new = publish(repo, remote, base, outputs)
        git(repo, "update-ref", FEED_REF, new, base)
        confirm_publication(new, trust, changes)
        print("Verified public renewal at", new)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--feed", type=Path, required=True, help="persistent full bare clone of update-feed")
    parser.add_argument("--anchor", help="require the remote feed to descend from this trusted feed commit")
    parser.add_argument("--channel", action="append", choices=sorted(update.CHANNELS),
                        help="require this published channel (repeatable; default: all published)")
    parser.add_argument("--renew-before-days", type=int, default=5)
    parser.add_argument("--days", type=int, default=14)
    parser.add_argument("--publish", action="store_true", help="sign and publish due channels (default: check only)")
    parser.add_argument("--config", type=Path, help="private external Android signing profile")
    args = parser.parse_args()
    try:
        run(args, update.strict_json((update.ROOT / "updates/trust.json").read_bytes()))
    except (ValueError, KeyError, TypeError, OSError, subprocess.CalledProcessError) as exc:
        parser.exit(1, f"Renewal stopped: {exc}\n")


if __name__ == "__main__":
    main()
