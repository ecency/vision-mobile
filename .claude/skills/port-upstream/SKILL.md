---
name: port-upstream
description: Use when a new @ecency/render-helper or @ecency/sdk version is out and the native app must follow it ("render-helper 2.5.x is out, port it", "SDK got a bump", "is the golden vector on the latest SDK?", "web fixed it in render-helper, bring it to mobile"), or when render or golden fixtures must be regenerated; covers the upstream diff, the regen script, the Node-dependent fixtures, the Kotlin port, the docs that name the version and filing upstream bugs found on the way.
argument-hint: render|sdk [version]
---

# Port an upstream release

The native core reproduces two npm packages from ecency/vision-web: `@ecency/render-helper` (`shared/.../core/render`,
oracle install `tools/render`) and `@ecency/sdk` (operations, signing, wallet and RC math, bridge reads; oracle
install `tools`). Their fixtures are written by `tools/render/generate-*.mjs` and `tools/golden/generate*.mjs`
(tools/README.md). A port is the same three commits each time: fixtures from the new version (red), the Kotlin port
(green), docs that name the version. One version per round; several releases out at once are ported in order, one
commit pair each (as 2.5.53 to 2.5.57 were in #3721).

## 1. What changed upstream

```sh
OLD=$(node -p "require('./tools/render/package.json').dependencies['@ecency/render-helper']")   # or tools/package.json, @ecency/sdk
NEW=$(npm view @ecency/render-helper version)
gh api "repos/ecency/vision-web/compare/$(npm view @ecency/render-helper@$OLD gitHead)...$(npm view @ecency/render-helper@$NEW gitHead)" \
  --jq '.files[] | select(.filename|startswith("packages/render-helper/src")) | "\(.status) \(.filename)"'
```

- Each published version carries its commit as `gitHead`; the compare lists the source files between the two (use
  `packages/sdk/src` for the SDK). Read the full diff of each (`gh api .../compare/A...B --jq '.files[]|select(...)|.patch'`
  or a vision-web clone, fetch only) and the package `CHANGELOG.md`, which names the vision-web PRs.
- Map each changed TS file to its Kotlin twin: README "Render pipeline" and `docs/post-rendering.md` (its "Custom
  rules in the <version> port" section, the rule inventory per version). For the SDK, `git grep` the function names (`normalizeEntry`,
  `isCastVote`, builders) in `shared/src/commonMain`: golden headers name the SDK functions they pin.
- A change that touches nothing native mirrors (web-only components, typings) needs only the fixture run to prove it.

## 2. Fixtures from the new version (the failing test)

```sh
node .claude/skills/port-upstream/regen.mjs render --to "$NEW"    # or: sdk --to 2.9.10
```

The script bumps the pin and lockfile, moves the version literals inside the generators (the version guards of
`generate-wallet.mjs` and `generate-platform.mjs`, their header install lines, the version
`generate-transform-fixtures.mjs` writes into its output) and prints each moved line, reads each generator's command
from its own header, makes the `GOLDEN_MODULES` scratch installs those headers name with the pinned SDK, runs every
generator (`generate-wax.mjs` last), and prints what this run changed and every line that still names the old
version. `--only url-fixtures,proxy-fixtures` runs a subset; without `--to` it checks that the committed fixtures
reproduce. It needs network (npm; `generate.mjs` reads public Hive nodes, `generate-idna-tables.mjs` the Ada source).
It works on the checkout in the current directory, so on a branch made before this skill existed run it by its path
in a `development` checkout from your worktree root.

Read the output before committing:

- **Node-dependent outputs.** `url/UrlFixtures.kt`, `url/IdnaTables.kt`, the `EmbedCase` rows of
  `dom/SanitizeFixtures.kt` (Ada, Node's URL parser) and the ranges of `CardAutolinkTable.kt` (V8's Unicode data)
  change with the Node version, not the package. Keep them as committed (`git checkout -- <file>`) unless the
  package change is about them (#3731 did the same). The script prints the Ada version they were made with.
- **Old version labels.** A generated file a past bump did not rerun keeps the older version in its header (the
  `GoldenVectors.kt`, `MemoGoldenVectors.kt` and `LinkOpGoldenVectors.kt` headers named 2.9.7 under a 2.9.9 pin), so a
  run without `--to` can show header-only changes: commit them with the next bump.
- **`sdkSignature` lines** in `GoldenVectors.kt` and `AuthGoldenVectors.kt` change on every run (the SDK signs with extra
  entropy; tests recover the key). Commit them with the rest; any other line that changes is a real difference.
- `generate-wax.mjs` must end with "wax and the SDK vectors agree on every transaction"; a disagreement is a
  serializer difference between the SDK and hived: stop and report it.
- Run the area's tests and see them fail on the fixture assertions, not on compilation:
  `./gradlew :shared:testAndroidHostTest --tests 'com.ecency.core.render.*'` (SDK: `'com.ecency.core.hive.*'`
  and the tests that read the changed golden files: `git grep -l <GoldenFileName> shared/src/commonTest`).
- New behaviour with no case yet: add inputs to the generator (new ones in their own object, so the seeded random
  cases keep their names; README "Render pipeline"), synthetic text only, never real posts (public repo).

Commit: `test: render fixtures from render-helper <NEW>` (or `chore: golden vectors from @ecency/sdk <NEW>` when
no Kotlin changes).

## 3. Port to Kotlin

- Port the upstream change into the twin file the same way it is written there (same order of checks, same regex
  source through `JsRegex`), and keep render work off the main thread (`AppDispatchers.render`).
- `TransformDeviations` / `DomGoldenTest.securityDeviations` hold deliberate differences with a reason; a listed case
  that starts matching the oracle fails `securityDeviationsStillDiffer`, so remove it in the same commit.
- Green the tests from step 2, then the corpus run when the change touches rendering of real bodies (README "Render
  pipeline", local only, `corpus/` is gitignored), then the arm64 links (`:shared:linkDebugFrameworkIosSimulatorArm64
  :shared:linkReleaseFrameworkIosArm64`).
- Commit: `fix: port render-helper <NEW> to the Kotlin renderer`.

## 4. Docs that name the version

The script's "still naming" list is the checklist; lines that record history (a fix "as of 2.5.45") keep their
version. Usually: README "Render pipeline" (and the DOM paragraph above it) or the README wallet golden command,
`docs/post-rendering.md` (the custom rules heading and the rules this version adds), the status line and each fixed
item in `docs/upstream-render-helper-issues.md`, and `tools/README.md`. Generated files are
rewritten by rerunning their generator, never edited by hand. Commit: `docs: the render port follows render-helper <NEW>`.

## 5. Bugs found in the upstream package

- Reproduce in Node against the published package first, from the repository root (the package expects `window`,
  as the generators set it):

  ```sh
  node --input-type=module -e "globalThis.window = globalThis
  const rh = await import(process.cwd() + '/tools/render/node_modules/@ecency/render-helper/dist/node/index.mjs')
  console.log(rh.renderPostBody('**input** <b>here</b>', true, false))"
  ```
- The fix belongs upstream: search ecency/vision-web issues (open and closed) and file one with its issue template:
  input, output, expected, the version. Then either wait for the release and port it, or, when the port cannot wait,
  add a native fix listed in `docs/upstream-render-helper-issues.md` with what native does instead and a test.
- Never file what the native port does wrong as an upstream bug: compare with the oracle output first.

## Checklist

- [ ] Compare of the two `gitHead`s read; every changed source file mapped to native or ruled out.
- [ ] `regen.mjs` run; Node-dependent files reverted unless the change is theirs; wax agrees.
- [ ] Tests red on fixtures before the port, green after; arm64 links run.
- [ ] Every "still naming" line updated or knowingly left (historical notes keep their version).
- [ ] Upstream bugs filed in vision-web (searched first); native-only fixes recorded in the upstream issues doc.
