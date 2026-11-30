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
PKG=@ecency/render-helper PKG_JSON=tools/render/package.json SRC=packages/render-helper/src   # render
# PKG=@ecency/sdk PKG_JSON=tools/package.json SRC=packages/sdk/src                         # SDK
pin() { node -e "let s='';process.stdin.on('data',d=>s+=d).on('end',()=>console.log(JSON.parse(s).dependencies[process.argv[1]]))" $PKG; }
BASE=$(git show origin/development:$PKG_JSON | pin) OLD=$(pin < $PKG_JSON)   # the base branch's pin, this worktree's pin
[ "$BASE" != "$OLD" ] && echo "this branch moved $PKG $BASE -> $OLD: finish that release (steps 2 to 4, tests green) before the next"
# the NEXT release after OLD, not the latest: one release per round, in order
NEW=$(npm view $PKG versions --json | node -e "let s='';process.stdin.on('data',d=>s+=d).on('end',()=>{const v=JSON.parse(s),o=process.argv[1];const i=v.indexOf(o);console.log(i>=0&&i+1<v.length?v[i+1]:o)})" $OLD)
[ "$OLD" = "$NEW" ] && echo "nothing to port: $PKG $OLD is the latest release"
A=$(npm view $PKG@$OLD gitHead) B=$(npm view $PKG@$NEW gitHead)
: "${A:?no gitHead for $PKG@$OLD}" "${B:?no gitHead for $PKG@$NEW}"   # an empty one would list every file as deleted
VW="${TMPDIR:-/tmp}/vision-web-port"   # a blobless clone, a few seconds; never a working checkout
[ -d "$VW" ] || git clone -q --filter=blob:none --no-checkout https://github.com/ecency/vision-web "$VW"
git -C "$VW" fetch -q origin && git -C "$VW" diff --name-status $A $B -- $SRC
git -C "$VW" diff $A $B -- $SRC $(dirname $SRC)/CHANGELOG.md
```

- "nothing to port" means this worktree already pins the latest release: stop. Otherwise port NEW (steps 2 to 4),
  then run this step again: OLD is now the release just ported, NEW the one after it.
- Each published version carries its commit as `gitHead`. Use the clone, not the GitHub compare API: the API lists at
  most 300 files, and a range of a few releases touches more across the monorepo, so a filtered compare silently
  misses package files. The package `CHANGELOG.md` names the vision-web PRs.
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

- **Node-dependent outputs.** `url/UrlFixtures.kt` and `url/IdnaTables.kt` (Ada, Node's URL parser) change with the
  Node version only: keep them as committed (`git checkout -- <file>`). `dom/SanitizeFixtures.kt` (its `EmbedCase`
  rows) and `CardAutolinkTable.kt` (its ranges) are mixed: they also carry the package's own output, so keep their
  other changes and revert only those rows or ranges (`git checkout -p -- <file>`). All of this unless the package
  change is about them (#3731 did the same). The script prints the Ada version they were made with.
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
