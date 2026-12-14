# Local application consent

Local apps now receive the same explicit Allow/Deny interface as remote clients,
with local identity supplied by Android instead of a remote client claim. A local
app's first rejected Binder `open` registers a bounded, expiring consent request
and posts a notification with Allow/Deny actions. Tapping the notification opens
the confirmation screen. No MIDI discovery, device handle, port, stream or write
is permitted before authorization. The Binder call is not blocked waiting for UI;
its existing `UNAUTHORIZED` error remains compatible with older clients.

Approval is stored against the exact package name and signing certificate. Denial
and revocation are also remembered, so automatic retries do not repeatedly ask.
The operator can change either decision under **Local application access**, now
near the top of the TRAMP settings screen. Existing approvals remain valid after
an update or phone restart; same-certificate clients remain preauthorized.

The service rechecks authorization on requests and observes changes to the grant
store. Revoking an app closes that app's live connections and releases its leases;
other apps keep theirs. A pending approval is rechecked against the UID's current
package/signing identity, so uninstall/reinstall, UID reuse or re-signing cannot
inherit an outstanding grant. Requests reuse the existing bounded consent gate,
expiry and notification action protection. Local retries reuse one request even
in the interval between a decision and its persistence.

Android 14+ requires explicit client cooperation before a background bound service
can open an activity. TRAMP therefore provides a notification for every eligible
unknown local client. Foreground clients may open the existing server launcher
with action `dev.tramp.action.REVIEW_LOCAL_ACCESS` after receiving `UNAUTHORIZED`.
This action opens the pending consent UI, or the local-access list if a decision
has already been saved. It never creates a request or grants access based on intent
extras. The confirmation activity remains non-exported.

John's Prima Vista now does this once per controller session, only while its
activity is resumed. It also offers **Authorize in TRAMP** for a manual retry.
Successful connection clears the previous authorization error. Its public edition
contains none of this integration. No TRAMP Android library or Binder ABI change
is needed, and no MIDI operation is replayed after authorization.

Both consent and settings screens apply system-bar/cutout insets so controls stay
above Samsung's three-button navigation area. The local access list is no longer
buried beneath remote transport and diagnostic settings.

Android platform reference: [background activity launch restrictions](https://developer.android.com/about/versions/14/behavior-changes-14#background-activity-starts).

## Verification (2026-12-14)

Commands, using the matching existing signing identity for each installed app:

```sh
# TRAMP-Server
./gradlew :app:assembleDebug :app:testDebugUnitTest :app:lintDebug
# Prima Vista
./gradlew :app:assembleJohnDebug :app:assemblePublicDebug \
  :app:testJohnDebugUnitTest :app:testPublicDebugUnitTest \
  :app:lintJohnDebug :app:lintPublicDebug
```

All 140 server tests pass, including eight local-consent regressions. Both
server lint and the two Prima Vista lint tasks pass with zero errors. Both
Prima Vista builds and their focused unit tests pass; the public APK isolation
check still passes.

The server tests include local prompt deduplication, explicit approval, persistent
denial, expiry/cancellation, stale identity rejection, reauthorization and the
race between a decision and persisting it. See `tools/local-auth-fixture/README.md`
for the small test app used for real Binder checks.

On Samsung SM_G996U1:

- Updated TRAMP Server and Prima Vista with `install -r`, retaining their different
  existing signing identities, settings, server identity, grants and app data.
- An independent test client triggered the notification and was approved; a new
  process could open the Binder connection without requesting approval again.
- A second fresh client automatically opened the Allow/Deny screen. Deny was
  exercised, then persisted across force-stop/relaunch. It remained unchecked in
  the accessible local-app list without a new consent prompt.
- Unchecked Prima Vista's existing approval: its WIDI read subscription ended and
  Android's native output-port reader count fell to zero. The BLE MIDI registration
  remained intact. Restoring the checkbox allowed its remembered device to reconnect.
- The local app checkboxes were directly tappable around the middle of the display,
  clear of the navigation bar. No keyboard workaround was needed.
- Removed both temporary test clients. Prima Vista's approval was restored, and
  P45 Controller's Binder connection remained present.

The tests exercised consent and resource cleanup, not new physical key/pedal,
audible playback or timing-accuracy acceptance. No commits or publication.
