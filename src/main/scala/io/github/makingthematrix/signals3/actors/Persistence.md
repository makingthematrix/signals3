<!-- vibe-session: 854dfc5e-8e01-8b55-a936-5c0b7ac06295 -->
# Persistence

Persistence enables shutting down and restarting an actor with exactly the same state. It is intended for **planned shutdown and restart** — not for crash recovery. A crashed actor restarts with a fresh default state; persistence is not involved in the "let it crash" scenario.

**Scope of v1**: single actors only. System-wide snapshot/restore is deferred.

**Planned for v2**: persisting and recovering the whole system. This will likely start from an instance of `ActorSystem` and traverse all actors held by it, persisting each one and then recovering them in the correct order (respecting parent-child relationships). Make `Spawn` use `ActorData`. Write a serializer for SystemMsg and add them to ActorData. Add class tags to ActorData and implement logic for re-creating actors with Msg and State types known from these class tags, not before. Similarly, add a field denoting the concrete subclass of Actor - which enables logic for creating actors as subclasses of BaseActor (necessary for ActorSystem).

## Architecture

Persistence is deliberately simpler than the logging architecture — there is no dedicated `PersistenceActor`. Instead:

* A singleton `object Persistence` holds the user-provided `Persist` instance, similar to how `object Logger` holds the `Logger` instance.
* Actors call `Persistence.persist(this)` directly (on-demand) or trigger it automatically via lifecycle hooks (on-close).
* No system messages are involved. No actor indirection.

### Core types

```scala
trait Serializer[T] {
  def serialize(t: T): String
  def deserialize(s: String): Option[T]  // None if malformed — no exceptions
}

object Serializer {
  def noSerializer[T]: Serializer[T]       // serialize → "", deserialize → None
  given Serializer[Unit]  = ...            // defaults for common types
  given Serializer[Int]   = ...
  given Serializer[Double] = ...
  given Serializer[Float] = ...
  given Serializer[Boolean] = ...
  given Serializer[String] = ...
}

trait Persist {
  def persist(data: ActorData): Try[Unit]
  def recover(actorId: ActorId): Try[ActorData]  // Failure(InvalidIdException) if not found
}

case class ActorData(
  version: Int = ActorData.CurrentVersion, // schema version, validated on recovery
  id: ActorId,
  state: String,              // serialized via Serializer[State]
  behaviorStack: List[PBehId], // top-first
  onInit: Set[BehId | TBehId],
  onInitFailed: Set[FailId],
  onPause: Set[BehId | TBehId],
  onPauseFailed: Set[FailId],
  onUnpause: Set[BehId | TBehId],
  onUnpauseFailed: Set[FailId],
  onClose: Set[BehId | TBehId],
  onCloseFailed: Set[FailId],
  onBeat: Set[TBehId],         // TBehId only, by design
  onBeatFailed: Set[FailId],
  heartbeatId: HeartBeatId,   // registry id for HeartBeatStrategy
  children: Set[ActorId],
  parent: ActorId,             // empty = no parent
  system: ActorId,             // empty = no system
  tags: Set[String],           // ActorTag names
  messages: List[String]       // serialized via Serializer[Msg]
)
```

Id fields use their opaque types — all `String` at runtime, so JSON serialization works without custom serializers. Use `.str` on any id to get its string form. `state`, `tags`, and `messages` are plain strings (serialized user data). An empty id (e.g. `ActorId.Empty`) signifies absence.

### Object Persistence

```scala
object Persistence {
  def set(persist: Persist): Unit
  def persist[Msg, State](actor: Actor[Msg, State]): Try[Unit]
  def recover[Msg : {ClassTag, Serializer}, State : {ClassTag, Serializer}]
             (actorId: ActorId)(using ExecutionContext): Try[Actor[Msg, State] & Closeable & Pausable]
}
```

Serializers are context bounds on `BaseActor`, `ActorBuilder`, and `ActorSystem` — not `using` clauses on individual methods. `Persistence.persist` takes no serializer arguments; they come from the actor's own context bounds via `toActorData`. `Persistence.recover` uses context bounds since it has no actor instance to draw them from.

**Breaking change (post-Phase 4)**: `Persist.recover` changed from `Try[Option[ActorData]]` to `Try[ActorData]`, and `Persistence.recover` from `Try[Option[Actor[...]]]` to `Try[Actor[...]]`. "Not found" is now `Failure(InvalidIdException(actorId))` instead of `Success(None)`. Existing `Persist` implementations must be updated.

## Trigger semantics

Persistence fires in two ways:

1. **On-demand**: `Persistence.persist(actor)` — the user decides when to snapshot.
2. **On-close** (opt-in): setting `persistOnClose` on an actor (via `ActorBuilder.withPersistOnClose()`) makes closing it automatically persist a snapshot before shutdown completes. The persist runs after `runOnClose` succeeds but before the message queues are drained and the lifecycle registries wiped. A persist failure is logged and does not prevent the shutdown. This uses an internal hook in `BaseActor.shutdown()`, not the user-facing `onClose` behavior registry.

Both triggers snapshot through `BaseActor.toActorData`, which **pauses the actor around the
snapshot and unpauses it after** (via the public `pause()`/`unpause()`, so the `onPause`/
`onUnpause` behaviors fire) unless the actor is already paused or closed — the captured state
and pending messages then describe the same point in time. A pause taken by someone else is
never lifted by a snapshot, and a failed pause is logged while the snapshot proceeds (best
effort). See `Persistence-Vulnerabilities.md`, finding 1.

## What is persisted

| Field | Source in `BaseActor` | Notes |
|---|---|---|
| `version` | `ActorData.CurrentVersion` | Schema version — **validated on recovery** (any other version fails) |
| `state` | `_state: State` | Serialized via `Serializer[State]` |
| `behaviorStack` | `mutable.Stack[PBehId]` | Full stack, not just the top |
| `onInit` | lifecycle registry | `Set[BehId \| TBehId]` — **id-based only** (temporaries excluded) |
| `onInitFailed` | lifecycle registry | `Set[FailId]` — **id-based only** (temporaries excluded) |
| `onPause` | lifecycle registry | `Set[BehId \| TBehId]` — **id-based only** (temporaries excluded) |
| `onPauseFailed` | lifecycle registry | `Set[FailId]` — **id-based only** (temporaries excluded) |
| `onUnpause` | lifecycle registry | `Set[BehId \| TBehId]` — **id-based only** (temporaries excluded) |
| `onUnpauseFailed` | lifecycle registry | `Set[FailId]` — **id-based only** (temporaries excluded) |
| `onClose` | lifecycle registry | `Set[BehId \| TBehId]` — **id-based only** (temporaries excluded) |
| `onCloseFailed` | lifecycle registry | `Set[FailId]` — **id-based only** (temporaries excluded) |
| `onBeat` | lifecycle registry | `Set[BehId \| TBehId]` — **id-based only** (temporaries excluded) |
| `onBeatFailed` | lifecycle registry | `Set[FailId]` — **id-based only** (temporaries excluded) |
| `heartbeatId` | `heartbeat: HeartBeatStrategy` | Registry id (see below) |
| `children` | `ConcurrentHashMap[ActorId, AnyActorRef]` | IDs only, **no recursion** — each child persists itself |
| `parent` | `Option[ActorRef[?]]` | `ActorId`; empty = none |
| `system` | `Option[ActorSystem[?]]` | `ActorId`; empty = none |
| `tags` | `Set[ActorTag]` | Tag names as strings |
| `messages` | `ConcurrentLinkedQueue[MsgEntry]` | Messages only — **pending asks (Promises) are dropped** |

**Not persisted**:
- The `sysMsgs` queue — system messages are transient control messages. We may revisit this decision in a later version, once we know better how the persistence feature works in practice.
- Pending ask `Promise` handles — they cannot be serialized; pending asks are dropped on persist.
- Child actor data — children are persisted separately, not recursively.
- **Temporary lifecycle behavior ids** — temporaries are bound to the original actor instance (their closures capture the actor reference). Only id-based registrations (`addId`/`addFailId`) survive persistence. Use id-based registration if you need lifecycle behaviors to survive recovery.

## Heartbeat strategy registry

`HeartBeatStrategy` has four cases. `Linear` and `Reactive` hold only `FiniteDuration` values and can be serialized directly. `CustomLinear` and `CustomReactive` hold **functions** (`() => FiniteDuration` and `Boolean => FiniteDuration`) which cannot be serialized.

A registry similar to `Behaviors` maps ids to strategy instances. It lives in the `HeartBeatStrategy` companion object, keyed by `HeartBeatId`:

```scala
object HeartBeatStrategy {
  def register(id: HeartBeatId, strategy: CustomLinear | CustomReactive): Boolean
  def register(strategy: HeartBeatStrategy): HeartBeatId  // generates an id
  def unregister(id: HeartBeatId): Boolean
  def isRegistered(id: HeartBeatId): Boolean
  def idOf(strategy: HeartBeatStrategy): HeartBeatId      // strategy → id
  def get(id: HeartBeatId): Option[HeartBeatStrategy]     // resolves id → strategy
}
```

The user registers custom strategies under an id. `ActorData` persists the id. On recovery, the id is looked up in the registry. `Linear` and `Reactive` strategies bypass the registry — they are serialized directly as durations.

## Serialization of Msg and State

`Serializer[Msg]` and `Serializer[State]` instances convert to/from `String`, keeping `ActorData` free of any generic type parameters. Default instances are provided for common types (`Unit`, `Int`, `Double`, `Float`, `Boolean`, `String`). For other types, the user provides an implementation (e.g., with upickle, circe, or plain string manipulation) or uses `Serializer.noSerializer[T]` when persistence is not needed for that type. `deserialize` returns `Option[T]` — `None` for malformed input, never throws.

For simplicity, we assume `Msg` and `State` are enums, case classes, or sealed trait hierarchies — simple data structures holding no references to other instances, no functions (that is what Behaviors are for), and no complicated collections.

## Recovery process

Given an `actorId`, recovery proceeds as follows:

1. `Persistence.recover(actorId)` calls `Persist.recover(actorId)` to fetch the `ActorData`.
2. Validate the data: `data.id` must match the requested `actorId`, and `version` must be `ActorData.CurrentVersion` — otherwise recovery fails with `Failure(ValidationException)`.
3. Deserialize `state` via `Serializer[State].deserialize` — returns `Option[State]`; `None` means the data is malformed and recovery fails.
4. Rebuild the behavior stack from `behaviorStack` ids — each `PBehId` must still be registered in `Behaviors`.
5. Re-attach lifecycle behaviors from `onInit`, `onPause`, `onUnpause`, `onClose`, `onBeat` id sets, and failure behaviors from `onInitFailed`, `onPauseFailed`, `onUnpauseFailed`, `onCloseFailed`, `onBeatFailed` id sets.
6. Look up `heartbeatId` in the `HeartBeatStrategy` registry (or parse the serialized form for `Linear`/`Reactive`).
7. Reconstruct the `msgs` queue from `messages` (without reply promises).
8. Children are **not** automatically recovered — they must be recovered separately by their own ids.

## Error handling

`Persist` methods return `Try[T]` — errors are explicit values, not thrown exceptions (per the project coding standard). Callers pattern-match on `Success`/`Failure`.

- **Persist failure** (e.g., disk full): the `Try` is `Failure`; the caller decides whether to abort the close or log and continue.
- **Recovery failure** (e.g., corrupted data, id/version mismatch, missing behavior id): the `Try` is `Failure`; the actor starts with default state.

## Test dependencies

upickle (https://github.com/com-lihaoyi/upickle) is added as a **test-only** dependency. The core project remains dependency-free. Having a popular JSON library in tests helps verify that the `Serializer`/`Persist` contracts are easy for users to implement.

## Additional remarks
* Keep Scaladoc comments short. There is a point in TODO.md about going through the code and documenting it later.
* After implementing every big point on the roadmap, use the reviewer sub-agent, set to GLM 5.4 reasoning max. If possible, re-use a ready reviewer instead of spawning a new one.
* As always, take your time. I'm interested in the quality of the result, not the speed of response.
* Before starting every phase on the TODO list, /compact the session.
* Running the full suite of tests becomes very long now, with more than 750 tests. If not necessary, run only tests in actors/ as this is where most of the work is being done.

---

## TODO: Implementation roadmap

### Phase 0: Heartbeat strategy registry (in `HeartBeatStrategy.scala` companion object) — DONE

- [x] **0.1** Define the registry in the `HeartBeatStrategy` companion object following the `Behaviors` registry pattern: a `ConcurrentHashMap[HeartBeatId, HeartBeatStrategy]` with all writes under a `lock` (same as `Behaviors` — the registry is accessed from many threads at once during persist/recover). Methods: `register(id: HeartBeatId, strategy: CustomLinear | CustomReactive): Boolean`, `get(id: HeartBeatId): Option[HeartBeatStrategy]`, `unregister(id: HeartBeatId): Boolean`, and `isRegistered(id: HeartBeatId): Boolean`.
- [x] **0.2** Implement the serialization strategy for `Linear` and `Reactive` heartbeats. Serialize them directly as strings (e.g., `"linear:100ms:5s"`) and bypass the registry. Keep the registry only for custom strategies. 
- [x] **0.3** Add a helper in `HeartBeatStrategy`: `def idOf(strategy: HeartBeatStrategy): HeartBeatId` that returns the registry id for a strategy — for `CustomLinear`/`CustomReactive` it looks up the id by value in the registry; for `Linear`/`Reactive` it returns a serialized form . If the strategy is a custom one not found in the registry, return empty string and log a warning.
- [x] **0.4** Add a helper in `HeartBeatStrategy`: `def strategyOf(id: HeartBeatId): Option[HeartBeatStrategy]` that reverses `idOf` — looks up the registry for custom ids, or parses the serialized form for `Linear`/`Reactive`. *(Update: implemented as `get(id)` — see the API sketch above.)*
- [x] **0.5** Create a test suite `HeartBeatStrategySpec` and write tests covering this functionality.

**Implementation notes (Phase 0):**
- Originally implemented as a separate `object HeartBeats` in `HeartBeats.scala` with `String` ids and test suite `HeartBeatsSpec`. Later merged into the `HeartBeatStrategy` companion object, switched to `HeartBeatId` opaque type, and renamed the test to `HeartBeatStrategySpec`.
- Serialization format uses milliseconds as `Long` values: `"linear:<ms_millis>:<tm_millis>"` and `"reactive:<short_millis>:<long_millis>:<tm_millis>"`. Sub-millisecond precision is lost (documented in scaladoc).
- **Review-driven change**: `register` now refuses ids starting with `"linear:"` or `"reactive:"` (returns `false` + logs a warning). The original spec documented the collision as a caveat; the reviewer flagged it as a silent data corruption risk (a custom strategy registered under a colliding id would be silently replaced by a parsed `Linear`/`Reactive` on recovery). The refusal makes the conflict loud. 24 tests pass, 0 warnings.
- **Review-driven fix**: `generateId` for custom strategies must use `HeartBeatId.prefix(...)` (which calls `IdGenerator.generate`), not `HeartBeatId("custom-linear-")` (which wraps a constant string). The constant caused all custom strategies to share one id and silently overwrite each other in the registry.

**What I did (Phase 0) :**
- Added HeartBeat.register(strategy) with generated ids, a method to generate an id for a strategy, and changed idOf(strategy) so that now it uses it.
- Decided that register(id, strategy) makes sense only for custom strategies.
- Decided to create `opaque type HeartBeatId`
- Merged `HeartBeats` with `HeartBeatStrategy`
- Switched from `HeartBeatStrategy` to ids in `ActorBuilder`
- Let the AI agent write more tests.

### Phase 1: Core types (new file `Persistence.scala` in `actors/`) — DONE

- [x] **1.1** Define the `Serializer[T]` trait with `serialize(t: T): String` and `deserialize(s: String): T`. Place it in the `io.github.makingthematrix.signals3.actors` package. By implementing it, the user will provide logic for serialization and deserialization 
  of the regular messages and the internal state of the actor.
- [x] **1.2** Define the `ActorData` case class exactly as specified in the "Core types" section above. Id fields use their opaque types; `state`, `tags`, `messages` are `String`. Use empty id for absent `parent`/`system`/`heartbeatId`.
  - [x] **1.2.1** Additionally, `ActorData` should include a version field for future schema evolution. Add `version: Int` as the first field, defaulting to `1`. For now, the field is unused (add the `@unused` annotation and a comment). *(Update: the field is now validated on recovery against `ActorData.CurrentVersion`, and `@unused` was removed — see finding 4's fix record in `Persistence-Vulnerabilities.md`.)*
- [x] **1.3** Define the `Persist` trait with `persist(data: ActorData): Try[Unit]` and `recover(actorId: ActorId): Try[Option[ActorData]]`.
- [x] **1.4** Define the singleton `object Persistence` following the `object Logger` pattern (see `Logger.scala:91`): a `@volatile private var instance`, a `set(persist: Persist): Unit` method, and a `reset(): Unit` for tests. The initial instance should be a no-op / silent default so the library works without persistence configured.
- [x] **1.5** Add `Persistence.persist[Msg, State](actor: Actor[Msg, State])(using Serializer[Msg], Serializer[State]): Try[Unit]`. Later, this method needs to extract all data from the actor through creating an `ActorData` instance (see Phase 2 for the required `BaseActor` changes) and call `instance.persist(actorData)`. For now, leave unimplemented (`= ???`).
- [x] **1.6** Add `Persistence.recover[Msg, State](actorId: ActorId)(using Serializer[Msg], Serializer[State], ExecutionContext): Try[Option[Actor[Msg, State]]]`. Later, implement the recovery process described in the "Recovery implementation" section below. Use `ActorBuilder` to reconstruct the actor. For now, leave unimplemented (`= ???`).
  - [x] **1.7** Create a test suite `PersistenceSpec`. Create a mock `Persist` instance and test registering/unregistering it in `Persistence`.

**Implementation notes (Phase 1):**
- `@static` annotation cannot be used on `noOpPersist` — `object Persistence` has no companion class (unlike `object Logger` which has `trait Logger`). Used a plain `private val` instead.
- `persist` and `recover` started as `???` placeholders (Phase 1). `persist` was implemented in Phase 2, `recover` in Phase 4.
- **Review-driven change**: removed `Persistence.reset()` from `afterEach` in `PersistenceSpec`. The AGENTS.md Testing Notes prohibit registry-wide resets in `afterEach` (can wipe another parallel suite's state mid-flight). Tests now set up singleton state explicitly within each test body.
- 8 tests pass, 0 warnings.

**What I did (Phase 1) :**
- Made ActorData final case class.
- ActorData held `String` for ids, instead of their opaque types. I decided to switch to opaque types. This will shift the work a bit in the direction of the user who provides  implementation for `Persist` but only slightly: there is `inline def str: String` method for every id. On the other hand, this will make `ActorData` easier to use within the actor system.

### Phase 2: Expose internal state for persistence — DONE

- [x] **2.0** Add a `private[signals3] def ids: Set[BehId | TBehId]` method to `BehaviorRegistry` (in `priv/BehaviorRegistry.scala`) that returns an immutable copy of the `behs` set. Then add `private[actors]` accessors in the owning traits/classes to expose the lifecycle registry IDs:
  - `Initializable.scala`: expose the `Init` registry ids as `private[actors] def onInitIds: Set[BehId | TBehId]`
  - `Pausable.scala`: expose the `Pause` and `Unpause` registry ids as `private[actors] def onPauseIds` and `private[actors] def onUnpauseIds`
  - `CanBeClosed.scala`: expose the `Close` registry ids as `private[actors] def onCloseIds`
  - `MutableActor.scala`: expose the `Beat` registry ids as `private[actors] def onBeatIds`
  - `BaseActor.scala`: expose `behaviorStack` as `private[actors] def behaviorStackIds: List[PBehId]` (top-first) and the `msgs` queue as `private[actors] def pendingMessages: List[Msg]` (messages only, no promises).
- [x] **2.1** In `BaseActor.scala`, create a method `private[actors] def toActorData(using Serializer[Msg], Serializer[State]): Try[ActorData]`. In its implementation, first make snapshot immutable copies of the message queue (`pendingMessages`), internal state, partial behavior ids (`behaviorStackIds`), children ids, all lifecycle behavior ids (`onInitIds`, `onPauseIds`, `onUnpauseIds`, `onCloseIds`, `onBeatIds`), heartbeat strategy id, tags, parent id, and system id. Then, use the two provided serializers to serialize all the messages and the internal state, and put all the collected data in an `ActorData` instance.
  - [x] **2.1.1** Serialize `behaviorStack` as is (top-first) and add a comment to the code that it should be deserialized in the reverse order to recreate the stack in the original order.
- [x] **2.2** Expose `toActorData` in `Actor` so that it can be used in `Persistence.persist`.
- [x] **2.3** Implement `Persistence.persist` as a method that first calls `toActorData` with provided serializers, and then calls `instance.persist(actorData)` for a provided `Persist` implementation.

**Implementation notes (Phase 2):**
- **Visibility deviation**: The TODO specified `private[actors]` for the accessors in `Initializable.scala`, `Pausable.scala`, and `CanBeClosed.scala`, but those files are in package `io.github.makingthematrix.signals3` (not `signals3.actors`), so `private[actors]` would not compile — `actors` is not an enclosing package. Used `private[signals3]` instead, which gives the same effective visibility from the `actors` subpackage. `MutableActor.scala` and `BaseActor.scala` (both in `actors`) use `private[actors]` as specified.
- **Opaque types in `ActorData`** (post-review refactoring): `ActorData` id fields use their opaque types (`ActorId`, `PBehId`, `BehId | TBehId`, `FailId`) instead of `String`. This eliminated all `.asInstanceOf[String]` / `.map(_.str)` conversions from `toActorData` — types flow through unchanged. `Persist` implementors use `.str` to get string forms when serializing.
- **Fail ids added post-review**: Each lifecycle registry has a `fails` set (`Set[FailId]`) alongside the `behs` set. Added `failIds` accessor to `BehaviorRegistry`, `onInitFailIds`/`onPauseFailIds`/`onUnpauseFailIds`/`onCloseFailIds`/`onBeatFailIds` accessors to the lifecycle traits, corresponding `onInitFailed`/`onPauseFailed`/`onUnpauseFailed`/`onCloseFailed`/`onBeatFailed` fields to `ActorData`, and `addOn*Failed`/`addOn*FailedF`/`addOn*FailedIds` methods to `ActorBuilder`. The `buildActor` method attaches fail ids via `onInitFailedId`/`onPauseFailedId`/etc., same partition-and-validate pattern as behavior ids.
- **Review finding f1 (accepted)**: The abstract `private[actors] def toActorData` on the public `Actor` trait means `Actor` cannot be extended outside the `actors` package. Added a scaladoc note directing users to `ActorBuilder`/`Actor.apply` instead of subclassing.
- **Review finding f2 (addressed)**: Added a comprehensive test covering lifecycle ids, fail ids, system, parent, and tags. Multi-entry behavior stack and children coverage deferred to Phase 6 (requires initialized actor for system message processing; `initialize=false` keeps the actor uninitialized for snapshotting).
- **Temporary ids are excluded from persistence snapshots** (Phase 6 reviewer finding f1, fixed): `BaseActor`'s constructor adds internal `onInit`/`onInitFailed`/`onCloseFailed` handlers via the sugar (`addTemporary`/`addTemporaryFail`). These closures capture the original actor instance — persisting them would re-attach the original's closures to a recovered actor (a cross-actor bug: the original's `onInit` would register the *original* with the system, the original's `onInitFailed` would close the *original*). `BehaviorRegistry.ids`/`failIds` filter out temporary ids via `filterNot(temporary.contains)`. Only id-based registrations (`addId`/`addFailId`) survive persistence.
- **Known limitation — regular sugar registrations — RESOLVED**: The sugar methods `onPause`, `onUnpause`, `onBeat`, `onPauseFailed`, `onUnpauseFailed`, `onBeatFailed` originally used `add`/`addFail` (regular registrations), so their closures — which capture the original actor instance — were NOT filtered from snapshots, and BaseActor's internal `onPauseFailed` handler was persisted and re-attached to recovered actors. The temporary-behaviors redesign (vulnerability #3 fix, see Post-roadmap fixes) resolved this: all sugar now registers via `addTemporary`/`addTemporaryFail`, so every sugar registration is temporary and filtered from snapshots. **Only id-based registrations survive persistence.**
- **Temporary lifecycle behaviors are not persisted** (Phase 3 review finding; semantics updated by the temporary-behaviors redesign): a run of an event never removes anything from the registry — the sugar syntax (`onClose { ... }`, `onInit { ... }`) registers via `addTemporary`, and the ids stay attached until the registry is reset on shutdown. They are excluded from snapshots by the `ids`/`failIds` filter (see the f1 note above), not by being consumed. Only id-based registrations (`onClose(behId)`, `ActorBuilder.addOnClose(behId)`) survive into the snapshot. This is consistent with the actor model: a temporary `onInit` bound to the original actor should not re-fire on recovery. Users who need lifecycle behaviors to survive persistence must use id-based registration. Phase 4 recovery inherits this semantics.
- `Persistence.persist` implemented as `actor.toActorData.flatMap(instance.persist)` — serializer exceptions are caught by the `Try` in `toActorData` and returned as `Failure`.
- 37 tests in `PersistenceSpec` (was 8 at Phase 1, +29 across Phases 2-6), 0 warnings.

**What I did (Phase 2) :**
- I realized I forgot about "fail ids" for each lifecycle events. They have to be stored/restored in the same way as their "not failing" counterparts.
- AI made the new methods `private[signals3]`. Since they are used only by `BaseActor.toActorData`, it's enough if they are `protected`. On the other hand, `toActorData` can be safely turned to public.
- Also, sprinkling new methods generously with `inline`.
- I added utility extension methods for the user to easier stringify `BehId | TBehId` identifiers.

### Phase 3: On-close persistence trigger in `BaseActor` - DONE

- [x] **3.1** In `BaseActor.scala`, add a step inside the `shutdown()` method to call `Persistence.persist(this)` **before** the actor's state is torn down. The persist call must happen after `runOnClose(this)` succeeds but before `resetOnClose()` / `resetOnInit()` etc. wipe the registries — otherwise the snapshot will be empty.
- [x] **3.2** The failure semantics: if `Persistence.persist` returns `Failure`,  log the error via `logError` and continue the shutdown (persistence failure should not prevent an actor from closing).
- [x] **3.3** Add an immutable flag to `BaseActor` constructor (e.g., `persistOnClose: Boolean = false`) so the on-close trigger is opt-in per actor. Update `ActorBuilder` with a `withPersistOnClose()` method. Expose the flag in `Actor`.
- [x] **3.4** Ensure `Persistence.persist` is NOT called when no `Persist` instance is set (the default no-op instance returns `Success(())` immediately, so this is naturally handled — verify this).
- [x] **3.5** Add to `PersistenceSpec` tests covering the on-close trigger: opt-in persist, opt-out no-persist, failure-does-not-prevent-close, no-op backend, ordering (id-based lifecycle ids + pending messages in snapshot).

**Implementation notes (Phase 3):**
- `BaseActor` constructor gained `persistOnClose: Boolean = false`. Serializers are **not** constructor params — they come from the `{ClassTag, Serializer}` context bounds on `BaseActor`, `ActorBuilder`, and `ActorSystem`. This was a post-Phase-3 refactoring: serialization is not optional, and context bounds eliminate the need to thread `Option[Serializer[...]]` through constructors. (`MutableActor` and the `Actor` trait deliberately do **not** carry the `Serializer` bound — they never touch serializers; `toActorData` is abstract on `Actor` and only `BaseActor` implements it.)
- `ActorBuilder.withPersistOnClose()` simply sets the flag — no `using` clause needed since serializers are context bounds. `withPersistOnCloseIf(p)` for conditional configuration.
- `persistSnapshot()` is called as the first statement in `shutdown()`'s success branch — after `runOnClose(this)` succeeds, before `failMsgEntries()` drains the message queue and `resetOn*()` wipe the registries. This ensures pending messages and id-based lifecycle ids are captured.
- On persist failure: `logError(..., tryFallback = true)` and shutdown continues.
- `Actor` trait exposes `val persistOnClose: Boolean = false`.
- `Persistence.persist(actor)` takes no `using` clause — the serializers come from the actor's own context bounds via `toActorData`.
- `Persistence.recover[Msg : Serializer, State : Serializer](actorId)(using ExecutionContext)` uses context bounds for serializers, matching the rest of the codebase.
- `Serializer.deserialize` returns `Option[T]` (not `T` with exceptions), aligning with the project's no-throw coding standard.
- Default `Serializer` instances provided for `Unit`, `Int`, `Double`, `Float`, `Boolean`, `String`. `Serializer.noSerializer[T]` for types that don't need persistence. No `Serializer[Any]` default — users with `Any` must explicitly opt in via `noSerializer[Any]` (the `Actor` scaladoc already discourages `Any` protocols).
- `LogActor` uses `Serializer.noSerializer[LogMsg]` — log messages are internal infrastructure and persisting them is not supported. (An earlier colon-delimited serializer was removed: it silently corrupted messages containing `:` and dropped the `Error` throwable field.)
- Reviewer findings addressed: (f1) temporary-id filtering documented in design notes above; (f2) ordering test added — id-based onClose id + queued messages verified in the stored snapshot.

**What I did (Phase 3) :**
- Decided that serialization is not optional. At minimum, the user may use the method `Serializer.noSerializer[T]` to create non-functioning serializers for their `Msg` and `State` types. On the other hand, this requirement allows to pass serializers as context bounds which shortens the code.
- Created a number of Serializers for primitive types, so that the users won't have to.

### Phase 4: Recovery implementation — DONE

- [x] **4.1** In `Persistence.recover`, after fetching `ActorData` from `Persist.recover`, deserialize the `state` field using `Serializer[State].deserialize` which returns `Option[State]`. A `None` result (malformed data) means recovery fails — return `Failure` with an appropriate exception.
- [x] **4.2** Rebuild the behavior stack: for each `PBehId` in `behaviorStack` (in reverse order — the stack was persisted top-first, so reverse to push bottom-first onto the new stack), verify with `Behaviors.isRegistered(id)`. If any id is missing, log a warning and skip it. Push valid ids onto a new `mutable.Stack[PBehId]`.
- [x] **4.3** Re-attach lifecycle behaviors: for each id set (`onInit`, `onPause`, `onUnpause`, `onClose`, `onBeat`), call the corresponding `actor.onInit(id)`, `actor.onPause(id)`, etc. with the `BehId | TBehId` values directly. Skip ids no longer registered in `Behaviors` (log a warning for each). Also re-attach failure behaviors from `onInitFailed`, `onPauseFailed`, `onUnpauseFailed`, `onCloseFailed`, `onBeatFailed` — call `actor.onInitFailedId(id)`, `actor.onPauseFailedId(id)`, etc. with the `FailId` values directly.
- [x] **4.4** ~~Resolve the heartbeat~~ — handled automatically by `ActorBuilder.buildActor`, which resolves `heartbeatId` via `HeartBeatStrategy.get` and falls back to `Actor.defBeat` with a warning if unresolvable. No separate step needed.
- [x] **4.5** Reconstruct the message queue: deserialize each string in `messages` via `Serializer[Msg].deserialize` (returns `Option[Msg]` — skip `None` results with a warning). Add a `private[actors] def enqueueRecovered(msgs: List[Msg]): Unit` method to `BaseActor` that adds `(msg, None)` entries directly to the `msgs` queue (bypassing `msgStream`). This must happen **after** the actor is built but **before** `initialize()` is called, so messages are waiting when the actor starts.
- [x] **4.6** Reconstruct the actor using `ActorBuilder[Msg, State](deserializedState)` with `.withId(data.id)`, `.withHeartbeatId(data.heartbeatId)`, and the behavior/lifecycle/fail ids from steps 4.2–4.3 (via `.addOnInit(...)`, `.addOnInitFailed(...)`, etc.). For tags: `ActorTag` is an open trait (users define their own), so only the well-known tags can be mapped back from strings — add a `private[actors] def tagFromName(name: String): Option[ActorTag]` helper in `ActorTag`'s companion that maps `"log"`→`Log`, `"stats"`→`Stats`, `"system"`→`System`, `"child"`→`Child`, and returns `None` for unknown names (log a warning for each unknown tag and skip it). Build with `initialize = false`, then enqueue messages (step 4.5), then call `initialize()`.
- [x] **4.7** Handle `parent` and `system` fields: these are `ActorId` values. Log them at debug level. The recovered actor cannot automatically re-link to parent/system instances yet - this functionality will be implemented in v2 (not documented yet).
- [x] **4.8** Handle `children` field: log the child ids at debug level. Do NOT attempt to recover children automatically (per spec). Document that each child must be recovered separately by its own id. This functionality will be implemented in v2 (not documented yet).
- [x] **4.9** Create tests in `PersistenceSpec` that cover `Persistence.recover`. Take notice that `parent`, `system`, and `children` cannot be recovered yet.

**Implementation notes (Phase 4):**
- `Persistence.recover` signature: `def recover[Msg : {ClassTag, Serializer}, State : {ClassTag, Serializer}](actorId: ActorId)(using ExecutionContext): Try[Option[Actor[Msg, State] & Closeable & Pausable]]`. The `ClassTag` bound is needed because `ActorBuilder` requires it. The return type includes `Closeable & Pausable` (matching `ActorBuilder.build()` at the time — `build` now returns `BaseActor`, see finding 5) so callers can close the recovered actor.
- `DeserializationException(actorId, field)` — returned as `Failure` when state deserialization returns `None`.
- Type widening (post-Phase 4 refactoring): `ActorBuilder` field/method types, lifecycle trait methods (`onPause`/`onUnpause`/`onClose`/`onInit`/`removeOn*`), `SystemMsg` cases (`AddOn*`/`RemoveOn*`), and `BaseActor` private handlers now uniformly accept `BehId | TBehId` for init/pause/unpause/close — matching `ActorData`'s field types. No casts needed for these. `onBeat`/`addOnBeats`/`AddOnBeat`/`RemoveOnBeat` deliberately accept only `TBehId` (see `MutableActor.onBeat` Scaladoc for rationale) — the `asInstanceOf[TBehId]` cast in `recoverFromData` for `data.onBeat` was later removed entirely: `ActorData.onBeat` is now `Set[TBehId]`, so `addOnBeats(data.onBeat)` needs no cast (finding 4).
- Behavior stack rebuild: `data.behaviorStack` is persisted top-first. Recovery iterates `.reverse` (bottom-first) calling `actor.setBehavior(id)` for each registered id, so the original top ends up on top. Unregistered ids are skipped with a `Logger.warn`.
- `BaseActor.enqueue(msgs)` — `private[actors]`, adds `(msg, None)` entries directly to the `msgs` queue, bypassing `msgStream`. Called after build, before `initialize()`.
- `ActorTag.tagFromName(name)` — `private[actors]` in the companion. Maps `"log"`/`"stats"`/`"system"`/`"child"` to the well-known tags; returns `None` for unknown (user-defined) tags, which are skipped with a warning.
- Parent, system, and children are logged at debug level but not re-linked — v2 feature.
- 10 new tests in `PersistenceSpec` (27 total): no-data, deserialization-failure, basic-recovery, behavior-stack, skip-unregistered-behavior, pending-messages, unknown-tags, round-trip, backend-failure, multi-entry-stack-order, heartbeat-lifecycle-restoration.
- Review findings addressed: (f1) multi-entry behavior stack ordering test added; (f2) heartbeat + lifecycle re-attachment test added; (f3) `initialize()` return value now checked — warning logged on failure.

**What I did (Phase 4) :**
- Added notes to the plan for v2: "Write a serializer for SystemMsg and add them to ActorData. Add class tags to ActorData and implement logic for re-creating actors with Msg and State types known from these class tags, not before. Similarly, add a field denoting the concrete subclass of Actor - which enables logic for creating actors as subclasses of BaseActor (necessary for ActorSystem)."
- Implemented the "future improvement" suggested by AI: "widen the `ActorBuilder` field/method types and lifecycle trait methods to uniformly accept `BehId | TBehId`, eliminating the need for casts."
- Simplified `Persistence.recoverFromData` and `Persistence.recover`
- Changed implementation of `BaseActor.enqueueRecovered` (now it's just `enqueue` as it might find other uses).

### Phase 5: Build configuration — DONE

- [x] **5.1** In `build.sbt`, add upickle as a **test-only** dependency to the `root` project: `"com.lihaoyi" %% "upickle" % "4.1.0" % Test` (verify the latest version at implementation time). Do NOT add it to the main `libraryDependencies`.

**Implementation notes (Phase 5):**
- Added `"com.lihaoyi" %% "upickle" % "4.4.3" % Test` to the `root` project's `libraryDependencies` (latest version at implementation time, was 4.1.0 in the TODO). Test-only scope — not added to the main dependencies. Verified: `tools/check --clean` 0/0, `PersistenceSpec` 27/27.

### Phase 6: Tests — DONE

- [x] **6.0** Some of those tests should already be implemented at the end of the previous steps. Only implement those that cover functionality not yet covered by existing ones.
- [x] **6.1** Define test fixtures: a simple `Msg` enum (e.g., `case class Increment(n: Int)`, `case object GetCount`), a simple `State` case class (e.g., `case class Counter(count: Int)`), and their `Serializer` implementations using upickle.
- [x] **6.2** Implement an in-memory `Persist` for tests: a `ConcurrentHashMap[ActorId, ActorData]` backing `persist` and `recover`. Also implement a failure-injecting variant that returns `Failure` on demand.
- [x] **6.3** Test `Serializer` round-trip: serialize then deserialize returns the original value.
- [x] **6.4** Test `Persistence.persist(actor)` on-demand: build an actor with state, a behavior, lifecycle behaviors, tags, and messages in the queue; call `persist`; verify the stored `ActorData` has all fields populated correctly.
- [x] **6.5** Test `Persistence.recover(actorId)`: persist an actor, then recover it; verify the recovered actor has the same state, same behavior stack, same tags, and can process messages.
- [x] **6.6** Test round-trip: build actor → persist → recover → verify recovered actor behaves identically (send it a message, check the response).
- [x] **6.7** Test on-close trigger: build an actor with `persistOnClose = true`, close it, verify `ActorData` was stored. ~~Covered by Phase 3 tests~~ — already implemented in `PersistenceSpec`.
- [x] **6.8** Test recovery with missing behavior ids: persist an actor, unregister a behavior from `Behaviors`, then recover — verify the behavior is skipped and a warning is logged.
- [x] **6.9** Test recovery with corrupted data: make `Persist.recover` return malformed `ActorData` (e.g., invalid state string) — verify `Failure` is returned.
- [x] **6.10** Test recovery when no data exists: `Persist.recover` returns `Failure(InvalidIdException)` — verify `Persistence.recover` returns `Failure`. (API changed post-Phase 4: `Success(None)` → `Failure(InvalidIdException)`.)
- [x] **6.11** Test heartbeat persistence: persist an actor with `Linear` heartbeat, recover, verify the heartbeat is restored. Repeat with a `CustomLinear` strategy registered in `HeartBeatStrategy`.
- [x] **6.12** Test that pending ask promises are dropped: enqueue an ask (with a promise), persist, recover — verify the recovered actor's message queue has the message but no promise attached.
- [x] **6.13** Test that `sysMsgs` are NOT persisted: send system messages, persist, verify `ActorData` has no trace of them.
- [x] **6.14** Test `HeartBeatStrategy` registry: register, get, unregister, duplicate id rejection.
- [x] **6.15** Test `Persistence` singleton: `set`, `reset`, default no-op behavior when unset.

**Implementation notes (Phase 6):**
- 37 tests in `PersistenceSpec` (was 27 at Phase 5, +10 in Phase 6). All 16 items covered plus 5 reviewer findings (f1-f5).
- **Reviewer findings f1-f5 addressed**: (f1) temporary ids now filtered from persistence snapshots via `BehaviorRegistry.ids`/`failIds` — fixes a latent cross-actor bug where recovered actors would re-attach the original's internal closures; (f2) end-to-end test (persistOnClose → initialize → process → close → recover → assert processed state); (f3) unresolvable heartbeatId → defBeat fallback test; (f4) per-message deserialization skip test; (f5) v1 boundary test (parent/system/children NOT re-linked).
- **6.1**: Added upickle-based fixtures — `CounterMsg` enum (`Increment`/`GetCount`/`Reset`) and `CounterState` case class, both `derives ReadWriter`. Serializers use `write`/`Try(read(_)).toOption`.
- **6.2**: `InMemoryPersist` now backed by `ConcurrentHashMap[ActorId, ActorData]`. Failure injection via `fail: Boolean` constructor flag (no separate variant class needed).
- **6.11**: Added `CustomLinear` heartbeat recovery test — verifies the registry id is persisted and restored.
- **6.12**: Ask promise dropping test — verifies `ActorData.messages` is `List[String]` (promises structurally excluded), and the recovered actor processes the message with no promise attached.
- **6.13**: sysMsgs exclusion test — sends `Pause`/`Unpause` system messages alongside a regular message, verifies only the regular message appears in `ActorData.messages`.
- **6.14**: Covered by `HeartBeatStrategySpec` (31 tests) — not duplicated in `PersistenceSpec`.
- Items 6.3-6.10, 6.15 were already covered by tests written during Phases 2-4.

**What I did (Phase 6) :**
- Found a bug where `onPauseFailed` event ids accumulated every persistence-recovery: The old event id was recovered but also a new event was recreated under a new id. Fixed.
- Added a test covering the whole path, together with actual persistence to a file.

### Phase 7: Documentation updates — DONE

- [x] **7.1** Add Scaladoc to all new public types (`Serializer`, `Persist`, `ActorData`, `Persistence`, `HeartBeatStrategy`, `HeartBeatId`) following the existing style in the codebase.
- [x] **7.2** Update this `Persistence.md` file: mark completed TODO items, add implementation notes for any deviations from the original spec, and record any vulnerabilities or bugs found during implementation.
- [x] **7.3** If `ActorData` or the recovery process changes during implementation, run `tools/doc-refs` to verify all `File.scala:NNN` references in markdown files are still accurate.

**Implementation notes (Phase 7):**
- **7.1**: Added Scaladoc to `HeartBeatId` (opaque type + companion object + key methods) — previously had none. Added Scaladoc to `HeartBeatStrategy.register(strategy)` and `HeartBeatStrategy.toId`. Fixed stale Scaladoc in `Persistence.recover` (was documenting the old `Success(None)` API) and `noOpPersist`. All other types (`Serializer`, `Persist`, `ActorData`, `Persistence`) already had adequate Scaladoc from earlier phases.
- **7.2**: All phase checkboxes marked DONE. Implementation notes present for every phase. Deviations documented: opaque types in `ActorData`, serializer context bounds (not optional params), `Persist.recover` breaking change (`Option` removed), temporary id filtering (f1 bug fix), per-instance temporary ids for `onPauseFailed` (accumulation fix — originally a deterministic fail id, replaced by the temporary-behaviors redesign, see Post-roadmap fixes), `onBeat` intentionally `TBehId`-only, regular-sugar limitation resolved by the same redesign.
- **7.3**: `tools/doc-refs Persistence.md` passes. The full-repo `tools/doc-refs` originally reported 23 stale refs in `LogActor.md` (references to `ActorImpl.scala`, renamed to `BaseActor.scala` before the persistence work began) — **since remapped**: all references now point at `BaseActor.scala`/`ActorSystem.scala` with current line numbers, and the full-repo `tools/doc-refs` passes (28/28 refs valid).

### Post-roadmap fixes

- **Vulnerability #1 (torn snapshot) — fixed**: `BaseActor.toActorData` now pauses the actor
  around the snapshot and unpauses it after (public `pause()`/`unpause()`, so `onPause`/
  `onUnpause` behaviors fire around every snapshot) unless the actor is already paused or
  closed; a failed pause is logged and the snapshot proceeds (best effort). The wrap lives in
  `toActorData` — the choke point of both triggers — because `persistSnapshot()` runs only on
  an already-closed actor, where `pause()` refuses to run. Residual limitation: a message in
  flight when the pause lands can still be processed mid-snapshot, and system messages still
  process while paused; waiting for in-flight processing would self-deadlock when persist is
  called from inside a behavior. Full record in `Persistence-Vulnerabilities.md` (finding 1).
  Tests: 4 new cases in `PersistenceSpec`; one pre-existing test updated to assert the pause
  count delta, since snapshots now fire `onPause` themselves.
- **Vulnerability #2 (custom heartbeat lost) — fixed**: `Actor.apply` (and, by delegation,
  `Actor.serial` and the `Unit`-state overloads) and `ActorSystem.apply` now register custom
  heartbeat strategies in `HeartBeatStrategy` before constructing, and the `BaseActor`
  constructor is `private[actors]` — direct construction outside the `actors` package is a
  compile error, and subclassing `BaseActor` outside the package is equally impossible, so
  the vulnerable path is closed by construction. `register(strategy)` is
  idempotent for an equal strategy, so repeated factory calls do not grow the registry.
  Caveat: the boundary is a convention, not a hard wall — code declaring itself in the
  `actors` package can still construct `BaseActor` directly.
  Full record in `Persistence-Vulnerabilities.md` (finding 2). Tests: 2 new cases in
  `PersistenceSpec` (`Actor.apply` persist/recover round-trip, `ActorSystem.apply` persist),
  each proven to fail without its respective fix.
- **Vulnerability #3 (onPauseFailed closure captures the original actor on recovery) — fixed**:
  the deterministic-id approach (one shared `fail-onpause-for-$id` id per actor id, kept on
  duplicate registration) was replaced by the temporary-behaviors redesign. `BehaviorRegistry`'s
  `oneshots` became `temporary`: a run of an event never unregisters anything, and `reset()`
  unregisters the temporary ids from `Behaviors` when the lifecycle owner cleans up
  (close/shutdown). All sugar methods (`onPauseFailed`, `onInit`, `onClose`, `onBeat` and their
  `*Failed` counterparts) register via `addTemporary`/`addTemporaryFail` under a freshly
  generated id per registration, and `BaseActor`'s constructor registers its internal
  `onPauseFailed` handler through that sugar — so every actor instance (the original and each
  recovery) gets its own id and its own closure: no shared id, no discarded registration, no
  cross-actor capture. Temporary ids are excluded from persistence snapshots (the
  `ids`/`failIds` filter), and shutdown unregisters them from `Behaviors`, so nothing
  accumulates across recovery cycles either. Full record in `Persistence-Vulnerabilities.md`
  (finding 3). Tests: the accumulation test in `PersistenceSpec` expects 0 persisted internal
  `onPauseFailed`/`onCloseFailed` ids across recovery cycles.

