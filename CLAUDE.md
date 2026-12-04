Ecency mobile 4.x for Hive: iOS (SwiftUI, `iosApp/`) and Android (Compose, `androidApp/`) over one Kotlin
Multiplatform core (`shared/`, `com.ecency.core`). It ships as the update of the React Native 3.x app (same app ids)
and imports its accounts in place; the RN app's last state is the tag `rn-3.x-final`. README.md is the authority on
each feature area: read the area's section before changing it, and keep it current.

Area rules live in `.claude/rules/` and load for the files they name; procedures are in `.claude/skills/`.

## Commands

```sh
./gradlew --no-daemon :build-logic:test :shared:testAndroidHostTest :androidApp:testDebugUnitTest :androidApp:lintDebug  # the PR check
./gradlew :shared:testAndroidHostTest --tests 'com.ecency.core.app.NavigationTest'           # one class while working
./gradlew :shared:linkDebugFrameworkIosSimulatorArm64 :shared:linkReleaseFrameworkIosArm64   # after any shared/ change
scripts/ios-sim.sh --test                                                                     # all iOS tests (Mac)
```

## Rules

- PRs target `development`. Never add labels: they trigger workflows. File base-branch failures you find as issues.
- RN parity: match the RN app unless README marks a deliberate difference. Read it with `git show rn-3.x-final:<path>`
  and name the RN file in comments where behaviour follows it.
- Native means native: no runtime JavaScript. JS runs only offline in `tools/` to generate golden fixtures.
- UI copy comes only from `src/config/locales/en-US.json`; never edit the other locale files (Crowdin writes them).
- Test first: write the issue's **Acceptance tests**, see them fail on the assertion (not a compile error), then code.
  The PR body lists each test, the command, the red assertion and the green run, or the issue's `No test-first: <reason>`.
- Run only the touched test classes while working, the full suites once at the end. A new guard must bite: weaken it, see
  a test fail, undo that edit by hand (not `git checkout -- <file>`, which drops uncommitted fixes); README "Mutation checks".
- Public repo: never commit signing keys, keystores, profiles, Firebase configs, `.env` files, tokens, DSNs or real
  account keys (test data uses throwaway keys), and keep PRs free of infrastructure details.
