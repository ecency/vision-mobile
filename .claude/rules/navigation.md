---
paths:
  - "shared/src/commonMain/kotlin/com/ecency/core/app/Navigation.kt"
  - "shared/src/commonMain/kotlin/com/ecency/core/app/*Link*.kt"
  - "shared/src/commonTest/kotlin/com/ecency/core/app/*Navigation*.kt"
  - "shared/src/commonTest/kotlin/com/ecency/core/app/*Link*Test.kt"
  - "iosApp/EcencyApp/App/AppContainer.swift"
  - "iosApp/EcencyApp/App/Navigation.swift"
  - "androidApp/src/main/kotlin/com/ecency/app/MainActivity.kt"
  - "iosApp/EcencyApp/Screens/RootView.swift"
  - "androidApp/src/main/kotlin/com/ecency/app/ui/EcencyApp.kt"
  - "androidApp/src/main/kotlin/com/ecency/app/ui/Navigation.kt"
---

# Navigation (`shared/.../app/Navigation.kt`)

- `RouteName`: every RN route with its title, `built` and `requiresLogin`. Unbuilt routes open `AppScreen.Pending`.
- `AppScreen`: the typed screens (sealed). `AppScreen.of(route, arg)` maps a route name to one.
- `NavState`: a value (tab, `stack`, `pane`, `drawerOpen`). `push`, `pushGated` (login for gated routes), `pushIn`
  (two panes on a wide window, README "iPhone Duo"), `back`, `open(entry, loggedIn)`, `afterAccountChange`.
  `encode`/`decode` save it (Android `SavedStateHandle`, iOS `UserDefaults` in `AppContainer.swift`): arguments are saved as plain text, so they
  never carry secrets, keys, memos or amounts.
- `NavEntry`: where a deep link or notification goes (an optional tab, then screens).
- Links: `LinkRouter.route(target)` turns body taps into a `Route`; `ContentLinks.entry(url)` / `contentEntry(url)` turn
  ecency.com (and other Hive frontend) URLs into a `NavEntry`; `AuthLinkModel` takes `ecency://`, `hive://` and the
  auth pages first. Every target is validated again with `SafeTarget`.
- iOS draws a screen in `DestinationView` (`Screens/RootView.swift`); Android in the `when (screen)` of
  `ui/EcencyApp.kt` with the `Navigator` of `ui/Navigation.kt`. Adding a screen: the `add-feature` skill.
