# Kitsune manager and SU consent

The Compose manager provides Hide/SuList, SU consent and System Mode. System Mode is
available in release and debug builds. From code 31024, installation uses explicit app consent
and automatic on-device checks, with no required host authorization or full data snapshots.

[Historical manager and consent test results](manager-pr13.json) cover the listed builds and devices.

## Moving from the View manager to Compose

Use the [View sources at c35e91a37](https://github.com/Jordan231111/KitsuneMagisk/tree/c35e91a37/app/apk-legacy) and the [original controls](https://github.com/Jordan231111/KitsuneMagisk/blob/8e854f378ebabe427f02d65615ddee57af5b53d0/app/src/main/java/com/topjohnwu/magisk/ui/settings/SettingsItems.kt) as comparison points. The following is a workflow checklist. Runtime evidence applies only to the named build and route.

| View entry or dialog | Compose destination and required result |
|---|---|
| Main, Home, update notes and environment repair | Home and Settings remain reachable from the launcher and shortcuts. Show version, package and protocol problems distinctly. Check update, cancel, retry and rotate during transfer. The App card tracks the active manager download. Keep project and upstream links separate. |
| Theme, dark mode and language | Settings → Color mode, Themes and Language. Keep the eight historical ordinals, light, dark and system choices, Android language override and Next defaults. Preview both modes, rotate, cancel, then apply a theme and restart. |
| App settings and downloads | Preserve channel, custom feed, DNS, checks, path, output naming, eligible shortcut and package actions. Test rejected URLs, denied permissions, missing file providers and retry. On API 23–29 request write access for public output. Check installation approval separately on API 26+. |
| Install, URL, second-slot and uninstall dialogs | Home → Install retains file, URL, direct, inactive-slot and eligible System Mode paths. Require the relevant confirmation, check prior data and backup hashes and cancel without writes. Keep restore and uninstall distinct. |
| Module picker, online install, Markdown, action and flash | Modules retains local confirmation, changelog, download, enable, removal, undo and action output. Check unavailable providers, offline updates, pending restart, interrupted operations and no replay after process death. |
| Access request, policies and revoke dialog | Keep denial, restricted and full access distinct. Only an explicit access change can enable a denied row. Check duration, shared UID, reauthentication, notification, logging, expiry and cancellation on both sides of a profile switch. |
| Core and access settings | Check eligibility, existing configuration, provider, hosts, authentication, tap protection, access scope, multiple users, namespace, default response, timeout, notifications and restrictions. Keep saved settings separate from authorization. Preserve older platform fallbacks. |
| Reboot menu and logs | Home shows available reboot targets and reads Safe Mode on open. With a failed save the state becomes unknown. Check the two log views, refresh, clear, export, full storage and the separate diagnostic report. |

The View module had no separate test source set. Keep the shared Android runner and the Compose preference, update, intent, terminal, policy and lifecycle tests. Run debug and production with touch, keyboard, large text and an accessibility service where permitted. The [device matrix](device-qualification.md) covers installed backend and recovery checks separately from APK replacement.

## Hide and SuList

The list and settings use `magisk --hide`, never raw SQL or the upstream negative
DenyList API. The running mode owns selection. A saved mode/provider change
requires a cold boot; the screen disables edits until that change is applied.
A failed read leaves the last loaded selection read-only. Refresh retries only the read.
The provider selection shows the saved choice, and an engine name describes the reported runtime only.
Every mutation is checked and followed by a fresh list read. A failed batch can
partly succeed, and the displayed selection reflects that result. Process names
are shell-quoted and validated again by the core. Custom/legacy process rows
remain removable. Filtering, system applications, expansion and process-level
selection are retained. Selection applies across Android users, as documented
in [the core policy](hide-policy.md), and does not itself grant root.

The built-in Zygisk choice remains explicit. External Hide requires the PR12
adapter; provider absence, conflicts, namespace failures, invalid names, reboot
requirements and database/connection errors are actionable failures, not checked
boxes. An engine label is not an external injection-health claim.

## Manager startup

The manager allows up to ten seconds for the initial shell handshake. A ready
provider can answer immediately. An external provider such as MuMu may display
its own permission prompt, and an unresponsive provider may delay startup.
This setting does not grant access, change the timer on Kitsune’s request dialog
or extend existing permissions. If the provider responds too late, close and
reopen the manager and check the available installation choices.

## Update checks and confirmations

Home observes channel and network changes while the page is active. A channel
change can start a check even if the previous server is still responding.
Rotate during a check and verify that the same connection and channel do not
trigger a second request. Returning from the background, switching networks
and choosing Refresh after a failure are separate cases.

Install can read saved notes for the installed version offline. A corrected
signed response for the same version takes precedence. Opening Install must
not start a second lookup. Never use cached notes to approve a download.

Review an update and leave its permission prompt open. If the offer changes
or expires, the user must review the new details. Never apply a previous
confirmation to a different download. Check the original signed response again
in the download service, including after a process restart.

For a custom feed, paste an oversized URL over a valid draft, rotate and try
to confirm. The editor must reject the whole paste. Cancel leaves the existing
feed intact. Editing the text again must run the normal HTTPS and channel checks.

Test cold starts with a stable connection and a network handoff separately.
Record request and response times for debug. A rejected signer must leave the
new notes unavailable and a later explicit retry must still work. Check the
visible notes on the matching production build without enabling request logging.
Preserve the crash buffer even when instrumentation reports success.

## Navigation and log refresh

Back from another top-level tab returns to Home. Back from Home leaves the
manager. Check both the bar and the rail. A cancelled gesture must leave the
page selected. A dialog or child screen handles its own Back action first.
Background pages must not consume events intended for the current tab.

The Runtime tab labels its Android log fallback. Only a successful file read enables
clearing the runtime file. A failed refresh offers retry instead of reporting an
empty history. Save log and Export diagnostics have separate outputs.

Clear a log while a refresh is in progress. A successful clear removes the
selected rows and their export text together. A late read must not restore
them. Keep the other log visible and report a failed clear without discarding
the previous contents.

## Returning to a file operation

An explicit shortcut replaces the whole pending destination. For example,
opening Settings after Install while the terminal is visible must leave no
Install dialog waiting on Home. Tapping the launcher icon alone preserves the
pending destination.

The local picker accepts file and content URIs. The network dialog takes an
HTTPS URL. Keep edited, applicable installation choices across the picker,
storage permission dialog and activity recreation. Hidden options use the
current device settings. A cancelled picker must leave the installer idle.

If Android reclaims the process, a file operation that had already finished
retains its recorded result. The full terminal transcript is not saved in
activity state. An unfinished operation reports failure. Returning to the
screen never starts the work again or offers a reboot for a file operation.

## SU consent and authentication

The `kitsune.su-consent.v1` capability identifies a paired manager/core protocol.
The daemon creates a private, per-request Unix socket under its owned runtime
path, accepts only the verified manager UID, and supplies the actual caller UID, PID, authentication
requirement and remaining deadline over that connection. The manager checks the
root peer. Launcher extras carry only the socket path; they cannot choose a UID,
FIFO file or remembered grant. The endpoint is removed after acceptance and the
connection is answered once. Older FIFO requests fail closed: update core and
manager together using the supported install route.

The request starts on **Once** unless a valid duration was explicitly saved
for that app. A remembered duration selects a choice, never a decision. Timeout,
cancellation and failed authentication must leave that preference unchanged.

The daemon bounds launcher retries and the complete response to seventy seconds,
including partial writes. It accepts only deny, allow or restricted allow and
known policy durations. It rejects disconnected callers, expired responses,
invalid authentication flags, changed root/multiuser settings and lost SuList
eligibility. Policy persistence happens in the daemon before acknowledgement;
the manager never persists a grant from an untrusted intent. Persistence uses an
atomic replacement with preserved notification/logging fields, compatible with
Android 6 SQLite; [UPSERT requires SQLite 3.24](https://www.sqlite.org/lang_upsert.html#history)
and failed on the older runtime lane. Only known integer decisions with a valid
integer expiry qualify. A one-time grant cannot be reused. The daemon checks timed
policies in SQLite on each request, so repeated use cannot extend their lifetime.
Only permanent database decisions can be reused through the three-second cache.
The automatic manager decision must check the APK identity again on each new
request. The dynamic payload must be a regular file belonging to the installed
manager UID in the current profile. A missing or invalid signing record fails
closed in both build variants. The cached file identity includes the device,
inode, owner and change time of the file actually read. A failed bootstrap
decision also expires immediately so that a verified repair can be used. CLI
policy changes invalidate that cache. Manager policy edits and database settings confirm the persisted value
before reporting success; failed writes reload policy or reset the settings view.
Legacy fingerprint migration retains its requirement if persistence fails. Root and the verified manager retain their existing recovery paths.

Usage callbacks report an existing decision. They cannot authorize requests.
The manager accepts the separate `log` and `notify` actions from earlier Kitsune
builds and the v31.1 combined notification with independent log and notification
flags. Missing or invalid decisions never display an approval. A legacy syntax
warning adds only a localized message. Command text stays out of notifications
and debug callback traces. Local history follows the caller's logging preference.
On a headless system, events must belong to the manager's nonzero user.
Only the unlocked foreground user may see a notification. A switch during
package resolution triggers a second visibility check before display.

The policy cache owns its `Arc` references under a mutex and serializes publication
with CLI invalidation. It never holds that mutex while waiting for consent. Launcher
children clear the daemon worker's blocked signal mask before `app_process`, matching
the existing C++ execution helper. Signal masks survive [fork and exec](https://man7.org/linux/man-pages/man7/signal.7.html);
the controlled Android 15 probe reproduced eight crashes with the inherited mask
and eight successful launches with a cleared mask. Repeated manager decisions and
240 concurrent shell-UID requests exercise the corrected paths.

Authentication protects **new grants and manager policy edits**. It does not
retroactively revoke existing grants or authenticate every command under a saved
grant. Disabled authentication still requires explicit consent unless the user
has deliberately selected automatic response. With authentication enabled,
automatic allow must show consent and authenticate. Both the daemon's requirement
and the manager's setting must be satisfied. Removing a screen lock never turns
authentication off. Cancellation, unavailable credentials, lockout, timeout and
process death before a valid response cannot issue a grant; late callbacks are ignored. The visible
request timer remains bounded when changing duration or opening authentication.

Historical mode 0 remains disabled. Every nonzero `su_biometric` value, including
system mode 1 and manager-biometric mode 2, requires Android-controlled
authentication. The separate `BIOMETRIC_WEAK` manager prompt is retired: the old
helper's availability check could silently disable it after enrollment/hardware
changes, while a separate weak-authenticator path added fallback state without
strengthening the daemon's authorization boundary. Existing nonzero values stay
nonzero until the user authenticates a settings change. Android owns confirmation
of the device PIN, pattern or password and its lockout behavior. Its [credential confirmation contract](https://developer.android.com/reference/android/app/KeyguardManager#createConfirmDeviceCredentialIntent(java.lang.CharSequence,java.lang.CharSequence))
returns no intent when a credential is unavailable; the manager denies that case.

Shared UIDs retain one policy row per Linux UID. Owner-managed requests display
the actual Android user while the daemon alone maps persistence to the owner's
policy UID. A root-service lookup resolves profile packages without assuming that
the owner has installed them. Unresolved policy rows remain visible by UID; the
UI does not delete grants merely because a profile is locked or unavailable. Owner-only, owner-managed and
per-user behavior remain daemon decisions. Hidden and normal managers use the
same signer checks and protocol. SELinux-disabled eligibility remains PR12/PR15;
the manager does not bypass a backend denial.

### Headless system accounts

On an Android system with a headless system account, user 0 runs background
services. Each interactive user can answer requests for that user's own apps.
The running daemon uses per-user policy keys and leaves the saved multiuser
setting intact. A phone without this mode still uses the saved setting.
The matching Compose manager displays the effective mode as read-only.

A new request cannot be approved from user 0, another user or a locked profile.
On API 31 and later the manager also asks Android whether its user is in the
foreground. The manager rechecks eligibility before sending a positive answer.
If the identity check fails, the manager closes the request. No approval is
copied between profiles. Test user switching and revocation against the
installed backend before claiming complete device support.

## System Mode, recovery and diagnostics

Home, Settings and System Mode share the current runtime check. Refresh queries
the running daemon through the existing shell and reads the installation record
independently. A previous response is labeled as such. A missing reply or an
unreadable record cannot trigger environment repair. A policy read has its own
result, even if the runtime answered. A pending update can coexist with a reply
from the previous build.

The status screen asks the manager's already-authorized root service for the transaction state.
This works while an update is pending and a new root shell cannot start. The service reads a
bounded receipt without executing it and returns only the status. Malformed or duplicate fields
produce an unknown state. If authorization is unavailable, the screen offers a retry. The installer checks the target,
policy and writable filesystem directly. Temporary recovery copies cover Magisk-owned paths;
user modules, policies and scripts stay in place. Recovery invokes the managed recovery entry
point after confirmation. A stored BOOT_VERIFIED state records a completed boot.
Emulator guidance calls for fully closing and reopening the player.

Diagnostic export uses an allowlist of build identities, API, headless system user mode, provider/Hide state,
transaction state and operation result codes. It excludes package selections,
serials, app commands, properties, environment variables and raw logs. Operation
results are session observations, not durable receipts. Raw root logs remain
viewable locally and can be saved separately. Keep exported compatibility details in maintainer reports.

## Historical manager behavior

Randomized manager packages retain the historical `com.*` shape and generated
signer. This reduces casual package-name matching; it is not invisibility or an
attestation guarantee. Payload signature checks, PR10 verified updates, bootstrap,
launch and restore remain mandatory. Without root, the hidden launcher renders
its recovery dialog and uses Android's installer to restore the full APK. It
checks the installed signer before asking Android to remove the old hidden app;
installation or uninstall cancellation does not silently claim restored root.
Rootless restoration uses default app preferences. Rooted hide/restore transfers
only the existing permitted preference subset through a root-authorized nonce bound
to the target UID and the sender's package, UID and signing certificate. Atomic
consumption rejects replay. Ordinary exported intents cannot supply migration
authority or trigger package-migration cleanup. Automatic-response, tapjacking,
reauthentication, request-timeout and shortcut-prompt preferences retain their
existing migration exclusions.
Stub revision 42 carries the launcher/preferences and uninstall-permission changes;
older stubs upgrade through the existing signed self-update path when root is
available, or open their Android app settings for cleanup after rootless restore. The global signature bypass remains retired.
Optional instrumentation is re-signed only when its installed APK shares the full
manager's signing identity; claiming the test package name is not sufficient.
The root service is connected before rendering rooted UI, including the old-stub
upgrade path; the signed self-update is requested from the initialized activity.

For original Full stable/R65/R66 installations, back up first and restore the old
full manager before changing development lines. Install the owned Next manager and
core through the supported route, reconfigure app preferences, then hide afresh.
The Next update service checks its own package and signer. Core data migration and
retained root policy/module data have separate rules from private app preferences.
[Package and signing transitions](build-info.md#historical-upgrade-rules)

The separate obsolete Lite distribution remains retired. Its usable configuration
is SuList, no enabled modules and Zygisk off. Users must persist SuList before
upgrading from an old Lite core, as described in the core policy. No table-name
heuristic silently converts Full into Lite.

The maintained product name and experimental warning retain the selected Next
identity, with upstream attribution. The inherited system-only GMS provider
restriction and deterministic policy `LIMIT 1` are retained. Module actions use
the maintained terminal. Orientation remains locked during flash/action screens;
action output remains available until explicitly closed, rather than silently
auto-closing successful output. This is the explicit replacement for the older
close/focus/auto-close variants. Background actions must not be replayed after
process death. Inactive-slot installation points users to Android System Updates'
Restart action; PR15 retains real-device OTA qualification.

Prompt protection also suppresses accessibility controls on the consent surface.
Its toggle is available on every API so trusted screen-reader users can opt out
while retaining Android credential authentication. Android 12+ overlay blocking
remains enabled independently.

Keep the [manager translations](build.md#reviewing-translations) complete. The five
Kitsune catalogs for Simplified and Traditional Chinese, Vietnamese, Russian and
Turkish also have a separate format-argument check. Run core lint for every locale.

The maintained libsu dispatcher handles root-service, parallel-request and
repackaged-manager operations. The legacy 5.x fork remains retired.

A prepared MuMu boot exposed a missing standard `su` entry after vendor root was
disabled, even though the owned runtime and daemon remained valid. The maintained
mount tree now also considers missing PATH directories under protected root-owned
system/vendor/product/system_ext parents. It creates them through the existing
mount machinery, never by writing the persistent partition or adding a second
late unmount engine. Existing symlinks and writable/unowned parents do not qualify
for this new candidate path. Application-PATH root is a required runtime test.
Missing children directly beneath a separate partition root are excluded: the
existing mount engine deliberately will not replace that root with tmpfs. The
ordinary-app fixture does not inherit the manager's `/debug_ramdisk` PATH addition,
so it detects a missing injection that a manager-only root test would miss.

The rooted installer sets per-app install-source authorization only on API 26+,
matching [Android's install-source contract](https://developer.android.com/reference/android/content/pm/PackageManager#canRequestPackageInstalls()).
The obsolete call on API 24 was unnecessary and exposed the native `appops`
client's Binder-shutdown crash. The crash check remains enabled.
