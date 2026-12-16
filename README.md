# anme-plak-muse
Standalone agent app with an embedded local agent computer. No Termux required.
Stage 1: PRoot + Alpine rootfs inside the app; shell runs, proof.txt persists, packages install via apk (see docs/).

## Versioning
`versionCode` increments by 1 with every release (1, 2, 3, ...).
The APK file is named `agent-computer-<versionCode>.apk` (e.g. `agent-computer-4.apk`)
so each build is easy to distinguish on the phone.
Note: the debug signing key currently changes with each GitHub Actions build,
so installing a new build may require uninstalling the old app first.
A stable debug keystore is a future fix.
