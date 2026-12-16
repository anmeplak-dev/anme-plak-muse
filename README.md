# anme-plak-muse
Standalone agent app with an embedded local agent computer. No Termux required.
Stage 1 (closed): PRoot + Alpine rootfs inside the app; shell runs, files persist, packages install via apk.
Stage 2: manage the agent computer — status, run commands, snapshot/restore workspace,
delete/recreate environment; Alpine downloads only after user approval (see docs/).

## Versioning
`versionCode` increments by 1 with every release (1, 2, 3, ...).
The APK file is named `agent-computer-<versionCode>-debug.apk` (e.g. `agent-computer-5-debug.apk`)
so each build is easy to distinguish on the phone.
Note: debug signing key changes with each GitHub Actions build, so installing
a new build may require uninstalling the old app first (stable keystore
attempt failed in CI twice and was dropped for now).
