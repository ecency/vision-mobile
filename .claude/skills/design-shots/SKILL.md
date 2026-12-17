---
name: design-shots
description: Use when a change to the native Ecency app touches anything the user sees and the owner should confirm the design before the PR ("share artifact so I can verify the design", "take screenshots on both platforms", "does Android look the same as iOS?", "looks too close to the screen edges", "check other sheets for the same gap"), or when screenshots of a screen are needed for a report; covers building from the worktree, opening a screen by launch arguments instead of taps, light and dark on iOS and Android, before and after shots, and the review page.
argument-hint: [screen or change]
---

# Design shots

The owner confirms every visible change on both platforms before the PR is opened. A shot is evidence only when it
comes from the code under review, shows the changed state, and sits beside its counterpart on the other platform.

## 1. Build what you are showing

- Install from the worktree being reviewed, not the main checkout: `scripts/ios-sim.sh` and `scripts/android-emu.sh`
  from the worktree root (they build, install and launch). `shots.sh` prints when each app was installed: a time
  before your last commit means an old build.
- iPhone Duo: `ECENCY_SIM_NAME="Ecency Duo" ECENCY_SIM_DEVICE="iPhone Duo" scripts/ios-sim.sh`, fold or unfold it
  yourself, then shoot with `ECENCY_SIM_NAME="Ecency Duo" ECENCY_SIM_DISPLAY=primary-1` (inner) or `primary` (outer).
- Changing an existing screen: take the "before" shots first, from a build of `origin/development` (another
  worktree), named `<screen>-before`.

## 2. Open the screen by arguments

```sh
S=.claude/skills/design-shots/shots.sh
$S "$OUT" settings openScreen=settings
$S "$OUT" community openScreen=route:COMMUNITY:hive-125125
$S "$OUT" governance ios.startTab=WALLET ios.demoGovernance=inactive android.walletTab=true android.demoGovernance=true
$S --platform android --themes dark --wait 12 "$OUT" perks openScreen=perks
```

Every launch is the offline fake data app with two signed in demo accounts. `KEY=VALUE` becomes `-KEY VALUE` on iOS
and an Android extra: true/false `--ez`, whole numbers `--ei`, the rest `--es`; force a type with a suffix
(`android.demoToastDelay:l=3000` for a long). `ios.` / `android.` send a key to one platform. Light and dark are the
system appearance and are put back afterwards. iOS fake data starts from a fresh store every launch; Android keeps
its settings and dismissed cards between runs, so a theme or language set earlier wins over the system: pass
`--fresh` (clears the app's data; refused unless the installed app is a debug build) when the shots must start clean.

Where the arguments are:

- `openScreen` values: the `switch options.openScreen` in `iosApp/EcencyApp/App/AppContainer.swift` and the
  `openScreen` lines in `androidApp/src/main/kotlin/com/ecency/app/MainActivity.kt`. `route:<ROUTE_NAME>:<arg>` opens
  any built route on both platforms (`RouteName` in `app/Navigation.kt`).
- Demo states (`demoGovernance`, `demoRcOffer`, `demoToast`, `demoChatHistory`, `lockDemo`, `pseudoLocale`, ...):
  `grep -oE 'get(Boolean|String|Int|Long)Extra\("[a-zA-Z]+"' androidApp/src/main/kotlin/com/ecency/app/MainActivity.kt`
  and `grep -o 'forKey: "[a-zA-Z]*"' iosApp/EcencyApp/App/*.swift`. The same state often has a different key or
  value per platform (iOS `-startTab WALLET`, Android `walletTab=true` or `openTab=WALLET`): check both before shooting.
- The debug skill lists the common iOS arguments (`-startTab`, `-openPost`, `-openLink`, `-forceDarkTheme`).
- No argument reaches the state (a sheet, a menu, a half typed form): add a debug entry next to the existing ones
  (the add-feature skill, "Debug entry"; debug builds only, fake data only), so the next check and the UI tests can use
  it too. Tapping by coordinates is the last resort: find the element with `adb shell uiautomator dump` and read its
  bounds instead of guessing, and never keep coordinates in a script.

`--scroll` swipes the Android screen up once before the shot, for content below a tall header (iOS screens scroll there through their own debug entry, as `-openScreen recap` does). `--wait` is how long the screen gets before the shot (8 s by default); raise it for a cold emulator, and look at
every shot before sharing it: a spinner or the feed instead of the screen means the wait or the argument was wrong.

## 3. What to shoot

- Every screen and state the change touches, on both platforms, light and dark: the empty, loading-finished, error and
  long-text states when the change affects them, RTL (`pseudoLocale=ar-XB`) when layout or direction changed.
- When the fix is a pattern (a gap, a margin, sheet height, edge padding), shoot the sibling screens that use the same
  component too and say which were checked: the owner asks for this.
- Motion (scrolling, a sheet opening): `adb shell screenrecord --time-limit 20 /sdcard/x.mp4` and
  `xcrun simctl io <udid> recordVideo x.mov`; share a few frames, not the video.

## 4. The page

```sh
$S --page "$OUT" "Governance card: design check"
```

writes `$OUT/index.html`: one row per screen name, iOS and Android, light and dark side by side, images inlined, each
captioned with its time. A shot the latest run of its screen did not take (a platform or theme failed, or one cell was
retaken alone) is outlined and captioned "earlier run": retake the whole screen before sharing, so the owner never
approves an old shot. Each shot has a `.run` file beside it for this. Put
`$OUT` in the session scratchpad, never in the repo. Publish it as an Artifact (private) and give the owner the link
with two lines per screen: what changed and what to look at. Fix what they point out, reshoot the same names, rebuild
the page, republish the same file. Open the PR after "design looks good", and name the checked screens in the PR body
(no shots in the public PR unless asked; they show fake data only, but keep the PR short).

## Checklist

- [ ] Both apps built from the worktree under review (install times after the last commit).
- [ ] Every touched screen and state on iOS and Android, light and dark; before shots for changed screens.
- [ ] Sibling screens with the same component checked.
- [ ] Each shot looked at before sharing; page published; owner's design OK before the PR.
