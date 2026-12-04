---
paths:
  - ".github/**"
  - "docs/release-builds.md"
  - "scripts/release-*"
---

# CI and release builds

- `test.yml` runs the PR command from CLAUDE.md on Linux (skipped for docs-only changes). No workflow builds or signs
  an app on a pull request (`codeql.yml` only compiles the Android Kotlin for analysis): `build-android.yml` and
  `build-ios.yml` build, sign and upload on pushes to `development` (iOS on GitHub's `xcode-27` image).
  `e2e-android.yml` runs the device tests by hand or on its label.
- Labels trigger workflows (`e2e-test`, `sync-translations`) and are set by hand by the maintainer.
- Releases, signing and secrets: `docs/release-builds.md`.
