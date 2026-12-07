#!/usr/bin/env python3
"""Use the protected publisher environment for a key recovery proof or feed renewal."""

import argparse
import base64
import binascii
import hashlib
import json
import os
from pathlib import Path
import re
import secrets
import shutil
import subprocess
import sys

try:
    from tools import build_info
except ImportError:
    import build_info


ROOT = Path(__file__).resolve().parents[1]
REPOSITORY = "Jordan231111/KitsuneMagisk"
TAG_REF = "refs/tags/kitsune-feed-publisher-v1"


def checked_context(operation, root):
    event = os.environ.get("GITHUB_EVENT_NAME")
    if (os.environ.get("GITHUB_REPOSITORY") != REPOSITORY or
            os.environ.get("GITHUB_REF") != TAG_REF or os.environ.get("GITHUB_REF_PROTECTED") != "true" or
            os.environ.get("GITHUB_WORKFLOW_REF") != f"{REPOSITORY}/.github/workflows/feed-publisher.yml@{TAG_REF}"):
        raise ValueError("The publisher requires its protected workflow tag in the maintained repository")
    event_file = json.loads(Path(os.environ["GITHUB_EVENT_PATH"]).read_bytes())
    if operation not in {"challenge", "renew"}:
        raise ValueError("Unknown publisher operation")
    if event == "push":
        allowed = operation == "challenge" and event_file.get("created") is True and event_file.get("deleted") is False
    else:
        allowed = event == "workflow_dispatch" and event_file.get("inputs", {}).get("operation") == operation
    if not allowed:
        raise ValueError("This event cannot perform the requested publisher operation")
    sha = os.environ["GITHUB_SHA"]
    run_id = os.environ["GITHUB_RUN_ID"]
    attempt = os.environ["GITHUB_RUN_ATTEMPT"]
    if not re.fullmatch(r"[0-9a-f]{40}", sha) or not all(re.fullmatch(r"[1-9][0-9]*", n) for n in (run_id, attempt)):
        raise ValueError("Invalid workflow run identity")
    tip = subprocess.check_output(["git", "-C", str(root), "rev-parse", "--verify", "HEAD"], text=True,
                                  env={k: v for k, v in os.environ.items() if not k.startswith("PUBLISHER_")
                                       and k not in {"GH_TOKEN", "GITHUB_TOKEN"}}).strip()
    if tip != sha:
        raise ValueError("Publisher checkout does not match the triggering commit")
    return sha, run_id, attempt


def write_profile(private, trust):
    try:
        key = base64.b64decode(os.environ.pop("PUBLISHER_KEYSTORE_B64"), validate=True)
        password = os.environ.pop("PUBLISHER_KEYSTORE_PASSWORD")
        alias = os.environ.pop("PUBLISHER_KEY_ALIAS")
    except (KeyError, binascii.Error) as error:
        raise ValueError("Missing or malformed publisher credentials") from error
    if not key or not password or not alias or any(c in password or c in alias for c in "\r\n\x00"):
        raise ValueError("Invalid publisher credentials")
    store = private / "signer.p12"
    passfile = private / "password"
    profile = private / "profile.json"
    store.write_bytes(key)
    passfile.write_text(password + "\n", encoding="utf-8")
    profile.write_text(json.dumps({"schema": 1, "storeType": "PKCS12", "keystore": str(store),
                                  "passwordFile": str(passfile), "alias": alias,
                                  "certificateSha256": trust["certificate_sha256"]}), encoding="utf-8")
    return profile


def recovery_proof(profile, trust, output, identity):
    commit, run_id, attempt = identity
    certificate = base64.b64decode(trust["certificate"], validate=True)
    if hashlib.sha256(certificate).hexdigest() != trust["certificate_sha256"]:
        raise ValueError("The public certificate does not match the trusted pin")
    # PKCS#10 signs a certificate request, a different message type from update metadata and APKs.
    subject = (f"CN={secrets.token_hex(32)},OU=KitsuneMagisk publisher recovery v1,"
               f"OU=commit {commit},OU=GitHub run {run_id} attempt {attempt},O={REPOSITORY}")
    output.mkdir(mode=0o700)
    request = output / "recovery.csr"
    result = subprocess.run(["keytool", "-certreq", "-storetype", "PKCS12", "-sigalg", "SHA256withRSA",
                             "-keystore", profile["keyStore"], "-storepass:file", profile["passwordFile"],
                             "-alias", profile["keyAlias"], "-dname", subject, "-file", str(request)], capture_output=True)
    if result.returncode:
        raise ValueError("Could not create the recovery proof with the pinned key")
    verified = subprocess.run(["openssl", "req", "-in", str(request), "-noout", "-verify"], capture_output=True)
    if verified.returncode or b"verify OK" not in verified.stdout + verified.stderr:
        raise ValueError("Recovery proof signature verification failed")
    request_key = subprocess.check_output(["openssl", "req", "-in", str(request), "-noout", "-pubkey"])
    trusted_key = subprocess.check_output(["openssl", "x509", "-inform", "DER", "-noout", "-pubkey"], input=certificate)
    if request_key != trusted_key:
        raise ValueError("Recovery proof does not use the pinned public key")
    (output / "certificate.der").write_bytes(certificate)
    print(f"Verified recovery proof for {trust['certificate_sha256']} at {commit}, run {run_id}/{attempt}")


def renew(profile, private, root):
    anchor = os.environ.get("PUBLISHER_FEED_ANCHOR", "")
    if not re.fullmatch(r"[0-9a-f]{40}", anchor):
        raise ValueError("Set PUBLISHER_FEED_ANCHOR to a reviewed update-feed commit")
    feed = private / "feed.git"
    remote = f"https://github.com/{REPOSITORY}.git"
    subprocess.run(["git", "clone", "--bare", "--no-tags", "--single-branch", "--branch", "update-feed",
                    remote, str(feed)], check=True)
    for key, value in (("user.name", "github-actions[bot]"),
                       ("user.email", "41898282+github-actions[bot]@users.noreply.github.com"),
                       ("credential.https://github.com.helper", "!gh auth git-credential")):
        subprocess.run(["git", "-C", str(feed), "config", "--local", key, value], check=True)
    subprocess.run([sys.executable, str(root / "tools/renew_updates.py"), "--feed", str(feed), "--anchor", anchor,
                    "--publish", "--config", str(profile)], check=True)


def run(operation, root=ROOT):
    identity = checked_context(operation, root)
    trust = json.loads((root / "updates/trust.json").read_bytes())
    if trust["repository"] != REPOSITORY:
        raise ValueError("The pinned publisher names a different repository")
    temporary = Path(os.environ["RUNNER_TEMP"]).resolve(strict=True)
    if temporary.is_relative_to(root.resolve()):
        raise ValueError("Publisher credentials require a directory outside the checkout")
    private = temporary / "kitsune-publisher-private"
    old_mask = os.umask(0o077)
    try:
        private.mkdir(mode=0o700)
        try:
            path = write_profile(private, trust)
            profile = build_info.signing_profile(path, root)
            if operation == "challenge":
                recovery_proof(profile, trust, temporary / "kitsune-recovery-proof", identity)
            else:
                renew(path, private, root)
        finally:
            shutil.rmtree(private)
    finally:
        os.umask(old_mask)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("operation", choices=("challenge", "renew"))
    try:
        run(parser.parse_args().operation)
    except (OSError, KeyError, ValueError, subprocess.CalledProcessError) as error:
        sys.exit(str(error))
