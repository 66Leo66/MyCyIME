# MyCyIME releases

[MyCyIME checks](https://github.com/66Leo66/MyCyIME/actions/workflows/build.yml)
runs the selected keyboard, clipboard and rendering tests on pushes to main and
dev branches, on pull requests and before signing. The full upstream suite is
available separately through the manual Full Test Suite workflow.

## Build or publish

Open [MyCyIME APK](https://github.com/66Leo66/MyCyIME/actions/workflows/release.yml),
select **Run workflow** on **main** and choose a mode.

| Mode | Result |
| --- | --- |
| `build` (default) | Unsigned ARM64 build for inspection |
| `sign` | Installable APK and SHA256SUMS in the run artifacts |
| `publish` | Signed APK and SHA256SUMS in a public GitHub Release |

Run artifacts expire after seven days. Releases remain available.
Manual publication creates a tag such as `v1.16.11.42` from the app version and
workflow run number. Pushing a new tag of the form `vX.Y.Z` or `vX.Y.Z.N`
also publishes a release. Tag only reviewed commits. Rerunning a job keeps
the same version code. Use a fresh run for a new build.

The APK targets **arm64-v8a** and downloads models on demand. The app still uses
the CyIME package ID and upstream update feed. Get fork updates from
[MyCyIME Releases](https://github.com/66Leo66/MyCyIME/releases).
The fork has a dedicated signing key. Before switching from a differently
signed build, export settings and dictionaries, switch to another keyboard
and uninstall the previous build. Future MyCyIME releases use the same key.

Expected MyCyIME signing certificate SHA-256

`e68713acf71a3c08f06f85203f122b31070aca93cf2c0b50698cd136dd74a17c`

## Maintenance

The `apk-signing` environment allows main and version tags. It holds the encrypted
secrets `SIGNING_KEY` (base64 keystore), `KEY_STORE_PASSWORD`, `ALIAS` and
`KEY_PASSWORD`. Its `CERT_SHA256` variable is the expected lowercase certificate
SHA-256 digest without separators. Keep the original keystore and passwords
backed up privately outside GitHub. The signing job runs after checks and assembly,
without checking out the repository. Only the publishing job can write releases.

When updating upstream, check the ARM64 translation library in
`.github/scripts/prepare-arm64.sh` and `app/build-logic/tasks-offline-translate.gradle.kts`.
The fork verifies both the pinned upstream APK and the extracted library.
Revisit the pins together when changing the native engine. Review the test
filters in `.github/scripts/check-fork.sh` when adding or renaming tests.
