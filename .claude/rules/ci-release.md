---
paths:
  - ".github/**"
  - "docs/release-builds.md"
  - "scripts/release-*"
---

# CI and release builds

- `test.yml` runs the PR command from CLAUDE.md on Linux (skipped for docs-only changes). No workflow signs or uploads
  an app on a pull request: `build-android.yml` and `build-ios.yml` build, sign and upload on pushes to `development`
  that touch app paths, or by hand (iOS on GitHub's `xcode-27` image). On a PR, besides `test.yml`, `codeql.yml` compiles the Android Kotlin for analysis, and
  `e2e-android.yml` builds debug APKs for the device tests when its `e2e-test` label is set (or by hand).
- Labels trigger workflows (`e2e-test`, `sync-translations`) and are set by hand by the maintainer.
- Releases, signing and secrets: `docs/release-builds.md`.
