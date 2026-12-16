# anme-plak-muse
Standalone agent app with an embedded local agent computer. No Termux required.
Stage 1 (closed): PRoot + Alpine rootfs inside the app; shell runs, files persist, packages install via apk.
Stage 2: manage the agent computer — status, run commands, snapshot/restore workspace,
delete/recreate environment; Alpine downloads only after user approval (see docs/).

## Versioning
`versionCode` increments by 1 with every release (1, 2, 3, ...).
The APK file is named `agent-computer-<versionCode>-debug.apk` (e.g. `agent-computer-5-debug.apk`)
so each build is easy to distinguish on the phone.
Debug builds use a stable debug keystore (`debug-keystore.b64.txt`, debug only,
standard android/debugkey passwords) so upgrades install over the old app
without uninstalling. Never use it for release signing.
