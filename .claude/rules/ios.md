---
paths:
  - "iosApp/**"
---

# iOS app (SwiftUI, `iosApp/`)

- `project.yml` is the source; `EcencySpike.xcodeproj` is generated and not committed. Regenerate after adding or
  removing Swift files: `cd iosApp && xcodegen generate`.
- The Xcode build runs Gradle itself ("Build Kotlin shared core": `:shared:embedAndSignAppleFrameworkForXcode
  :shared:generateAppleL10n`), so a shared change needs no separate step.
- `EcencyApp/App/AppContainer.swift` owns the environment, `nav`, the root `sheet` and alerts. `Observed<S>`
  (`App/Observed.swift`) mirrors a `StateModel` into SwiftUI and closes it with the view. Screens live in
  `EcencyApp/Screens`, post body drawing in `EcencyApp/Render`. Sheets: the `add-sheet` skill.
- Themed surfaces: `.themedSheet(...)` / `.themedFullScreenCover(...)` and `.themedList()`, never raw `.sheet(` or
  system background colours (`ThemedBackgroundLintTests`).
- Window size, not screen size: no `UIScreen.main`, device orientation or idiom (`ResizabilityTests`); read
  `\.viewportSize` and `\.displayScale`. Panes on iPhone Duo: README "iPhone Duo".
- Tests: `EcencyAppTests` (XCTest) and `EcencyAppUITests` (XCUITest, launched with `-fakeData YES`). One class, from
  `iosApp/`:

  ```sh
  xcodebuild test -project EcencySpike.xcodeproj -scheme EcencyApp \
    -destination 'platform=iOS Simulator,name=Ecency Spike' \
    CODE_SIGN_IDENTITY=- CODE_SIGN_STYLE=Manual DEVELOPMENT_TEAM= \
    -only-testing:EcencyAppTests/ShellTests
  ```

  Keep the ad hoc signing flags: the simulator Keychain refuses unsigned apps (`-34018`). All iOS tests:
  `scripts/ios-sim.sh --test`. Launch arguments and simulator scripts: the `debug` skill.
