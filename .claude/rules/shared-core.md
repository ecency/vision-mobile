---
paths:
  - "shared/**"
---

# Shared core (`shared/src/commonMain/kotlin/com/ecency/core`)

- `api/`: Hive RPC reads (`HiveApi`, `rpc/HiveRpcClient` with node failover), Ecency REST and private API clients
  (`api/ecency/*`, `EcencyRestApi`), broadcast builders (`api/broadcast/*Ops.kt`). One `EcencyApi` per process.
  Calls mirror what `@ecency/sdk` does, same methods and parameters.
- `hive/`: transaction serialization and signing, pinned to the SDK by golden vectors (`commonTest/.../hive`).
- `auth/`: logins, HiveSigner, HiveAuth, `SigningRouter`, `OperationAuthority`.
- `app/`: the presentation layer both UIs draw. `AppEnvironment` (one per process) owns the API, vault, session,
  signing and every model factory (`env.feedModel(...)`...). Models extend `StateModel<S>`: immutable state in a
  `StateFlow`, changed only on `AppDispatchers.main`; actions return at once and failures land in state as `AppError`.
- `render/`: a Kotlin port of `@ecency/render-helper` plus `render/blocks/BlockBuilder.kt` (post HTML to the native
  block model). Renders, and the parsing of the posts and lists the servers answer with, run on
  `AppDispatchers.render`, never main.
- `secure/`: the key vault over `SecureStore` (Android Keystore, iOS Keychain).

## Broadcasts

Every Hive write goes through `env.signing.broadcast` (`app/SigningModel.kt`): `broadcast(user, ops)` for repeat-safe
social and content writes, `broadcast(user, ops, authority, actionId)` for anything else (transfers, delegations,
claims, active-auth custom_json), with `actionId` made once from `env.idempotencyKey()`. A retry re-sends the same
action; never rebuild operations or a reply draft to retry. Procedure: the `add-mutation` skill.

## Swift interop and Kotlin/Native

- Swift sees the core as the `EcencyCore` framework. Suspend entry points are
  `@Throws(EcencyException::class, CancellationException::class)`. Swift sees no default arguments, so types Swift
  builds get explicit overloads (see `AppScreen.Profile(author)`).
- No `combine` of 5 or more flows (`NativeCompilerGuardTest`): it crashes the arm64 Apple compiler. Combine two at a
  time, and run the arm64 link tasks from CLAUDE.md.
- On text of any length write a repeated group as a possessive one (`(?:..)*+`), a single character class or a loop:
  Kotlin/Native's engine needs memory for each repeat of another group.
- Copy members never use Objective-C reserved words or method-family names (`ObjcNamesTest` holds the list): the
  framework header breaks.

## Tests (`shared/src/commonTest`, run on the Android host and iOS)

Models use `TestApp` (`app/TestApp.kt`: fake transport, in-memory vault, test dispatchers, fixed clock); RPC is
scripted with `FakeTransport` (`api/FakeTransport.kt`), Ecency REST with `app.authBackend.rest` / `privateApi`
(`AuthFakes.kt`). New operations get golden vectors from the SDK (the `port-upstream` skill regenerates them).
On a Mac: `./gradlew :shared:iosSimulatorArm64Test` (or `:shared:iosX64Test`).
