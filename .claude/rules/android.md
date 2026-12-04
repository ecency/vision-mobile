---
paths:
  - "androidApp/**"
---

# Android app (Jetpack Compose, `androidApp/`)

- UI is `src/main/kotlin/com/ecency/app/ui`. `ui/EcencyApp.kt` maps each `AppScreen` to its composable; models are
  kept per stack entry with `entry.get("key") { env.xModel() }` and wrapped in `Guarded` (the error boundary).
- Theme tokens are `EcencyColors` in `ui/Theme.kt`; dialogs, sheets and menus come from `ui/Windows.kt` so they follow
  the app language. Sheets: the `add-sheet` skill.
- Themed surfaces: `Scaffold(containerColor = colors.background)`, the shared `Spinner`, `PullToRefreshBox`
  (`ThemedBackgroundLintTest`).
- Accessibility: clickables name a `role`, icon-only buttons a label, text uses `blueText` / `redText`
  (`A11yLintTest`); every `TextStyle(...)` names its `textDirection` (`TextDirectionLintTest`).
- Tests: Robolectric Compose tests in `src/test` (`TestNode`, `compose.await(...)` from `ComposeAwait.kt`), one class
  with `./gradlew :androidApp:testDebugUnitTest --tests 'com.ecency.app.ShellFlowsTest'`. Keystore only in
  `src/androidTest` (`./gradlew :androidApp:connectedDebugAndroidTest`, emulator attached).
