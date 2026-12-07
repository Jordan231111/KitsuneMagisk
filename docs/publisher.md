# Signed feed publisher

The daily GitHub Actions schedule runs on the default branch with permission to dispatch one workflow. It dispatches `feed-publisher.yml` at `kitsune-feed-publisher-v1`. That tag contains the reviewed publisher, signer pin, and renewal policy. Renewal verifies the existing public channels, immutable release assets and qualification receipt before extending a due envelope. It uses a full bare clone of `update-feed` and a leased push. Initial publication and promotion have their own [release gates](release.md).

## Provision the publisher

1. Review the complete tagged tree, including every workflow that requests the `release-publisher` environment. Merge the workflow onto the default branch so GitHub can dispatch it.
2. Configure an active tag ruleset for the exact name `kitsune-feed-publisher-v1` that prevents updates and deletion. Control tag creation and bypass privileges. Protect `update-feed` from force pushes and deletion while permitting the publisher's normal fast-forward updates.
3. Configure the `release-publisher` environment's deployment policy to allow **only a tag** named `kitsune-feed-publisher-v1`, with no branch rules. Verify the live ruleset, deployment policy and the tag's reviewed commit before provisioning the key. Repository write access alone must not grant access to this environment from another ref.
4. Store the following as **environment secrets**. Use `PUBLISHER_KEYSTORE_B64` for the single-line base64 of the shared PKCS12, `PUBLISHER_KEYSTORE_PASSWORD` for its password, and `PUBLISHER_KEY_ALIAS` for its alias. The keystore must match `certificate_sha256` in the tagged [trust policy](../updates/trust.json).
5. For renewal, set environment variable `PUBLISHER_FEED_ANCHOR` to the full SHA of a reviewed `update-feed` commit containing the initial publication for this signer. The branch must descend from this anchor. The recovery challenge works before any channel is published.

The initial tag push runs a recovery challenge. If that run preceded secret provisioning, rerun it or dispatch a new challenge on the tag. Change publisher code by reviewing a new version and protecting a **new tag**. Update the environment allowlist and scheduler for that version.

## Verify a recovery proof

```sh
gh workflow run feed-publisher.yml --ref kitsune-feed-publisher-v1 -f operation=challenge
```

Download the run's `recovery-proof-<run>-<attempt>` artifact. It contains the public signer certificate and a self-signed PKCS#10 request. The signed subject binds a newly generated 256-bit nonce, the Kitsune recovery purpose, the repository, the reviewed commit and the run/attempt. The job requests no certificate from a CA. Compare the certificate digest with the trust policy and check the subject against the actual GitHub run.

```sh
openssl dgst -sha256 certificate.der
openssl req -in recovery.csr -verify -noout -subject -nameopt RFC2253
openssl req -in recovery.csr -pubkey -noout > request-public.pem
openssl x509 -inform DER -in certificate.der -pubkey -noout > signer-public.pem
cmp request-public.pem signer-public.pem
```

The proof establishes that the protected runner can sign with that key. Retain the proof with the recovery record and keep ownership and access-recovery instructions privately.

## Renew

```sh
gh workflow run feed-publisher.yml --ref kitsune-feed-publisher-v1 -f operation=renew
```

Scheduled and manual renewal use the same command. Channels that are still current keep their existing envelope. A missing publication, invalid signer, revoked channel, inconsistent release, or concurrent ref change fails the run. Inspect the failing check before retrying. The challenge job has read-only repository permissions. Only the renewal job gets repository contents write access. Both use disposable hosted runners and remove their private temporary files.
