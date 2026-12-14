# Local consent fixture

A tiny, independently packaged test client for real Android Binder consent checks.
It uses the repository's public AIDL definitions, without the client library. It
opens/closes only the Binder control connection: it sends no protocol requests,
discovers no devices, claims no ports and transmits no MIDI.

Use an existing **debug key with a different certificate from the installed
server**. Same-certificate apps are deliberately preauthorized. No key is generated
or copied by the script. Build output must be an absolute path outside this repo.
The script requires JDK tools, `zip`, Android platform 36 and build-tools 36.0.0:

```sh
export ANDROID_HOME=/path/to/android-sdk
export LOCAL_AUTH_TEST_KEYSTORE=/path/to/debug.keystore
bash tools/local-auth-fixture/build.sh /tmp/tramp-local-consent
adb -s PHONE install -r /tmp/tramp-local-consent/local-auth-test.apk
adb -s PHONE shell am start -n dev.tramp.localauthtest/.ConsentActivity
```

An unknown caller must produce a notification and an Allow/Deny activity. Allow
must return to the fixture and report an authorized Binder connection. Restart
it to check that approval persists. Deny must leave it unauthorized on restart,
without another pending consent request. **Review access** opens the local access
list after a saved denial, where the operator may change that decision.

An optional `LOCAL_AUTH_TEST_PACKAGE=dev.tramp.localauthdenytest` creates a second
independent identity for denial tests. Its activity component is
`dev.tramp.localauthdenytest/dev.tramp.localauthtest.ConsentActivity`.

Use the real MIDI app to check revocation of active reads: unchecking it under
**Local application access** must close that app's connections and leases while
other authorized apps remain unaffected. Recheck it afterwards. Never clear or
uninstall the production apps for these tests. Remove only the test fixture when
finished (`adb -s PHONE uninstall dev.tramp.localauthtest`, and the optional second
fixture package). Revoke its grant before removal.
