<!-- vibe-session: c3cb02e8-c844-e4c4-55f9-ff8659e28052 -->
# Persistence

Persistence enables shutting down and restarting an actor with exactly the same state. It is intended for **planned shutdown and restart** — not for crash recovery. A crashed actor restarts with a fresh default state; persistence is not involved in the "let it crash" scenario.

**Scope of v1**: single actors only. System-wide snapshot/restore is deferred.

**Planned for v2**: persisting and recovering the whole system. This will likely start from an instance of `ActorSystem` and traverse all actors held by it, persisting each one and then recovering them in the correct order (respecting parent-child relationships).

## Architecture

Persistence is deliberately simpler than the logging architecture — there is no dedicated `PersistenceActor`. Instead:

* A singleton `object Persistence` holds the user-provided `Persist` instance, similar to how `object Logger` holds the `Logger` instance.
* Actors call `Persistence.persist(this)` directly (on-demand) or trigger it automatically via lifecycle hooks (on-close).
* No system messages are involved. No actor indirection.

### Core types

```scala
trait Serializer[T] {
  def serialize(t: T): String
  def deserialize(s: String): T
}

trait Persist {
  def persist(data: ActorData): Try[Unit]
  def recover(actorId: String): Try[Option[ActorData]]
}

case class ActorData(
  id: String,
  state: String,              // serialized via Serializer[State]
  behaviorStack: List[String], // PBehId values as strings
  onInit: Set[String],         // BehId values as strings
  onPause: Set[String],
  onUnpause: Set[String],
  onClose: Set[String],
  onBeat: Set[String],         // TBehId values as strings
  heartbeatId: String,         // registry id for HeartBeatStrategy
  children: Set[String],       // ActorId values as strings
  parent: String,              // ActorId as string; empty = no parent
  system: String,              // ActorId as string; empty = no system
  tags: Set[String],           // ActorTag names
  messages: List[String]       // serialized via Serializer[Msg]
)
```

All fields are primitives, strings, or collections of them — no `Option`, no custom types. Empty string signifies absence (consistent with `ActorId.Empty` elsewhere in the codebase).

### Object Persistence

```scala
object Persistence {
  def set(persist: Persist): Unit
  def persist[Msg, State](actor: Actor[Msg, State])(using Serializer[Msg], Serializer[State]): Try[Unit]
  def recover[Msg, State](actorId: String)(using Serializer[Msg], Serializer[State]): Try[Option[Actor[Msg, State]]]
}
```

## Trigger semantics

Persistence fires in two ways:

1. **On-demand**: `Persistence.persist(actor)` — the user decides when to snapshot.
2. **On-close**: closing an actor automatically persists its state before shutdown completes. This uses an internal lifecycle hook, not the user-facing `onClose` behavior registry.

## What is persisted

| Field | Source in `BaseActor` | Notes |
|---|---|---|
| `state` | `_state: State` | Serialized via `Serializer[State]` |
| `behaviorStack` | `mutable.Stack[PBehId]` | Full stack, not just the top |
| `onInit` | lifecycle registry | `Set[BehId]` as strings |
| `onPause` | lifecycle registry | `Set[BehId]` as strings |
| `onUnpause` | lifecycle registry | `Set[BehId]` as strings |
| `onClose` | lifecycle registry | `Set[BehId]` as strings |
| `onBeat` | lifecycle registry | `Set[TBehId]` as strings |
| `heartbeatId` | `heartbeat: HeartBeatStrategy` | Registry id (see below) |
| `children` | `ConcurrentHashMap[ActorId, AnyActorRef]` | IDs only, **no recursion** — each child persists itself |
| `parent` | `Option[ActorRef[?]]` | `String`; empty = none |
| `system` | `Option[ActorSystem[?]]` | `String`; empty = none |
| `tags` | `Set[ActorTag]` | Tag names as strings |
| `messages` | `ConcurrentLinkedQueue[MsgEntry]` | Messages only — **pending asks (Promises) are dropped** |

**Not persisted**:
- The `sysMsgs` queue — system messages are transient control messages. We may revisit this decision in a later version, once we know better how the persistence feature works in practice.
- Pending ask `Promise` handles — they cannot be serialized; pending asks are dropped on persist.
- Child actor data — children are persisted separately, not recursively.

## Heartbeat strategy registry

`HeartBeatStrategy` has four cases. `Linear` and `Reactive` hold only `FiniteDuration` values and can be serialized directly. `CustomLinear` and `CustomReactive` hold **functions** (`() => FiniteDuration` and `Boolean => FiniteDuration`) which cannot be serialized.

A registry similar to `Behaviors` maps ids to strategy instances:

```scala
object HeartBeats {
  def register(id: String, strategy: HeartBeatStrategy): Boolean
  def get(id: String): Option[HeartBeatStrategy]
}
```

The user registers custom strategies under an id. `ActorData` persists the id. On recovery, the id is looked up in the registry. `Linear` and `Reactive` strategies may also go through the registry for uniformity, or be serialized directly as durations.

## Serialization of Msg and State

The user provides `Serializer[Msg]` and `Serializer[State]` instances for their types. These convert to/from `String`, keeping `ActorData` free of any generic type parameters. The library provides the `Serializer` trait; the user implements it (e.g., with upickle, circe, or plain string manipulation).

For simplicity, we assume `Msg` and `State` are enums, case classes, or sealed trait hierarchies — simple data structures holding no references to other instances, no functions (that is what Behaviors are for), and no complicated collections.

## Recovery process

Given an `actorId`, recovery proceeds as follows:

1. `Persistence.recover(actorId)` calls `Persist.recover(actorId)` to fetch the `ActorData`.
2. Deserialize `state` via `Serializer[State]`.
3. Rebuild the behavior stack from `behaviorStack` ids — each `PBehId` must still be registered in `Behaviors`.
4. Re-attach lifecycle behaviors from `onInit`, `onPause`, `onUnpause`, `onClose`, `onBeat` id sets.
5. Look up `heartbeatId` in `HeartBeats` registry.
6. Reconstruct the `msgs` queue from `messages` (without reply promises).
7. Children are **not** automatically recovered — they must be recovered separately by their own ids.

## Error handling

`Persist` methods return `Try[T]` — errors are explicit values, not thrown exceptions (per the project coding standard). Callers pattern-match on `Success`/`Failure`.

- **Persist failure** (e.g., disk full): the `Try` is `Failure`; the caller decides whether to abort the close or log and continue.
- **Recovery failure** (e.g., corrupted data, missing behavior id): the `Try` is `Failure` or `Success(None)`; the actor starts with default state.

## Test dependencies

upickle (https://github.com/com-lihaoyi/upickle) is added as a **test-only** dependency. The core project remains dependency-free. Having a popular JSON library in tests helps verify that the `Serializer`/`Persist` contracts are easy for users to implement.

---

## TODO: Implementation roadmap

### Phase 1: Core types (new file `Persistence.scala` in `actors/`)

- [ ] **1.1** Define the `Serializer[T]` trait with `serialize(t: T): String` and `deserialize(s: String): T`. Place it in the `io.github.makingthematrix.signals3.actors` package.
- [ ] **1.2** Define the `ActorData` case class exactly as specified in the "Core types" section above. All fields are `String`, `Set[String]`, or `List[String]` — no `Option`, no generics. Use empty string for absent `parent`/`system`/`heartbeatId`.
- [ ] **1.3** Define the `Persist` trait with `persist(data: ActorData): Try[Unit]` and `recover(actorId: String): Try[Option[ActorData]]`.
- [ ] **1.4** Define the singleton `object Persistence` following the `object Logger` pattern (see `Logger.scala:86-103`): a `@volatile private var instance`, a `set(persist: Persist): Unit` method, and a `reset(): Unit` for tests. The initial instance should be a no-op / silent default so the library works without persistence configured.
- [ ] **1.5** Add `Persistence.persist[Msg, State](actor: Actor[Msg, State])(using Serializer[Msg], Serializer[State]): Try[Unit]`. This method needs to extract all data from the actor (see Phase 2 for the required `BaseActor` changes) and call `instance.persist(actorData)`.
- [ ] **1.6** Add `Persistence.recover[Msg, State](actorId: String)(using Serializer[Msg], Serializer[State], ExecutionContext): Try[Option[Actor[Msg, State]]]`. Implement the recovery process described in the "Recovery process" section above. Use `ActorBuilder` to reconstruct the actor.

### Phase 2: Expose internal state in `BaseActor` and `BehaviorRegistry`

- [ ] **2.1** In `BaseActor.scala`, change `private val behaviorStack` to `private[actors] val behaviorStack` so `Persistence` can read it. Add a method `private[actors] def behaviorStackIds: List[String]` returning the stack as a list of strings (top-first or bottom-first — document the choice; recovery must reverse it consistently).
- [ ] **2.2** In `BaseActor.scala`, add `private[actors] def messageQueue: List[Msg]` that drains a **copy** of the `msgs` queue (do NOT mutate the live queue) and returns only the message payloads, dropping the `Promise` handles. Use `msgs.iterator.asScala.map(_._1).toList` — `ConcurrentLinkedQueue` iterators are weakly consistent and safe for this.
- [ ] **2.3** In `BaseActor.scala`, add `private[actors] def childIds: Set[String]` returning `children.keySet.asScala.map(_.str).toSet`.
- [ ] **2.4** In `BaseActor.scala`, expose the heartbeat strategy: add `private[actors] def heartbeatStrategy: HeartBeatStrategy = heartbeat`.
- [ ] **2.5** In `priv/BehaviorRegistry.scala`, add a method `private[signals3] def behaviorIds: Set[String]` returning the ids in the `behs` set as strings. This is needed because the lifecycle registries (`onInit`, `onPause`, `onUnpause`, `onClose`, `onBeat`) are `private` fields inside the traits `CanBeInitialized`, `CanBePaused`, `CanBeClosed`, and `MutableActor`.
- [ ] **2.6** In each lifecycle trait (`Initializable.scala`, `Pausable.scala`, `CanBeClosed.scala`, `MutableActor.scala`), add a `private[actors] def` method that delegates to the corresponding registry's `behaviorIds`. For example, in `CanBeInitialized`: `private[actors] def onInitIds: Set[String] = registry.behaviorIds`. Name them consistently: `onInitBehaviorIds`, `onPauseBehaviorIds`, `onUnpauseBehaviorIds`, `onCloseBehaviorIds`, `onBeatBehaviorIds`.
- [ ] **2.7** In `BaseActor.scala`, add a `private[actors] def snapshot[Msg, State](using Serializer[Msg], Serializer[State]): ActorData` method that collects all the data from steps 2.1–2.6 plus `_state`, `tags`, `parent`, `system` into an `ActorData` instance. This centralizes the extraction logic so `Persistence.persist` and the on-close hook both use the same path.

### Phase 3: Heartbeat strategy registry (new file `HeartBeats.scala` in `actors/`)

- [ ] **3.1** Define `object HeartBeats` following the `Behaviors` registry pattern: a `ConcurrentHashMap[String, HeartBeatStrategy]`, a `lock` for atomic writes, and methods `register(id: String, strategy: HeartBeatStrategy): Boolean`, `get(id: String): Option[HeartBeatStrategy]`, `unregister(id: String): Boolean`, and `isRegistered(id: String): Boolean`.
- [ ] **3.2** Decide and document the serialization strategy for `Linear` and `Reactive` heartbeats. Two options: (a) serialize them directly as duration strings (e.g., `"linear:100ms:5s"`) and bypass the registry, or (b) auto-register them in `HeartBeats` under a derived id. Option (a) is simpler and keeps the registry purely for custom strategies. Whichever is chosen, update the `heartbeatId` field semantics in `ActorData` accordingly.
- [ ] **3.3** Add a helper in `HeartBeats`: `def idOf(strategy: HeartBeatStrategy): String` that returns the registry id for a strategy — for `CustomLinear`/`CustomReactive` it looks up the id by value in the registry; for `Linear`/`Reactive` it either returns a serialized form (option a) or auto-registers and returns the id (option b). If the strategy is a custom one not found in the registry, return empty string and log a warning.
- [ ] **3.4** Add a helper in `HeartBeats`: `def strategyOf(id: String): Option[HeartBeatStrategy]` that reverses `idOf` — looks up the registry for custom ids, or parses the serialized form for `Linear`/`Reactive`.

### Phase 4: On-close persistence trigger in `BaseActor`

- [ ] **4.1** In `BaseActor.scala`, override the `shutdown()` method (or add a step inside it) to call `Persistence.persist(this)` **before** the actor's state is torn down. The persist call must happen after `runOnClose(this)` succeeds but before `resetOnClose()` / `resetOnInit()` etc. wipe the registries — otherwise the snapshot will be empty.
- [ ] **4.2** Decide and document the failure semantics: if `Persistence.persist` returns `Failure`, should the shutdown abort (return `Future.failed`) or log and continue? The spec says "the caller decides" — for the on-close trigger, logging the error via `logError` and continuing the shutdown is the safer default (persistence failure should not prevent an actor from closing).
- [ ] **4.3** Add a flag to `BaseActor` constructor (e.g., `persistOnClose: Boolean = false`) so the on-close trigger is opt-in per actor. Update `ActorBuilder` with a `withPersistOnClose()` method.
- [ ] **4.4** Ensure `Persistence.persist` is NOT called when no `Persist` instance is set (the default no-op instance returns `Success(())` immediately, so this is naturally handled — verify this).

### Phase 5: Recovery implementation

- [ ] **5.1** In `Persistence.recover`, after fetching `ActorData` from `Persist.recover`, deserialize the `state` field using `Serializer[State]`. Wrap in `Try` — a deserialization failure returns `Failure`.
- [ ] **5.2** Rebuild the behavior stack: for each id string in `behaviorStack` (in reverse order if the stack was persisted top-first), convert to `PBehId` and verify with `Behaviors.isRegistered(id)`. If any id is missing, log a warning and skip it (or fail — decide and document). Push valid ids onto a new `mutable.Stack[PBehId]`.
- [ ] **5.3** Re-attach lifecycle behaviors: for each id set (`onInit`, `onPause`, `onUnpause`, `onClose`, `onBeat`), convert strings back to the appropriate id type (`BehId`/`TBehId`) and call the corresponding `actor.onInit(id)`, `actor.onPause(id)`, etc. Skip ids no longer registered in `Behaviors` (log a warning for each).
- [ ] **5.4** Resolve the heartbeat: call `HeartBeats.strategyOf(heartbeatId)`. If empty string or not found, fall back to `Actor.defBeat` and log a warning.
- [ ] **5.5** Reconstruct the message queue: deserialize each string in `messages` via `Serializer[Msg]` and enqueue as `(msg, None)` entries (no reply promises). This must happen **after** the actor is built but **before** `initialize()` is called, so messages are waiting when the actor starts.
- [ ] **5.6** Reconstruct the actor using `ActorBuilder[Msg, State](deserializedState)` with `.withId(ActorId(data.id))`, `.withHeartbeat(resolvedHeartbeat)`, `.withTags(tags.map(ActorTag.apply))`, and the behavior/lifecycle ids from steps 5.2–5.3. Build with `initialize = false`, then enqueue messages (step 5.5), then call `initialize()`.
- [ ] **5.7** Handle `parent` and `system` fields: these are `ActorId` strings. The recovered actor cannot automatically re-link to parent/system instances (they may not exist). Log a warning if these fields are non-empty and document that re-linking is the caller's responsibility (the caller can use `ActorBuilder.withParent`/`withSystem` before calling `Persistence.recover`, or re-register after recovery).
- [ ] **5.8** Handle `children` field: log the child ids at debug level. Do NOT attempt to recover children automatically (per spec). Document that each child must be recovered separately by its own id.

### Phase 6: Build configuration

- [ ] **6.1** In `build.sbt`, add upickle as a **test-only** dependency to the `root` project: `"com.lihaoyi" %% "upickle" % "4.1.0" % Test` (verify the latest version at implementation time). Do NOT add it to the main `libraryDependencies`.

### Phase 7: Tests (new file `PersistenceSpec.scala` in `src/test/scala/.../actors/`)

- [ ] **7.1** Define test fixtures: a simple `Msg` enum (e.g., `case class Increment(n: Int)`, `case object GetCount`), a simple `State` case class (e.g., `case class Counter(count: Int)`), and their `Serializer` implementations using upickle.
- [ ] **7.2** Implement an in-memory `Persist` for tests: a `ConcurrentHashMap[String, ActorData]` backing `persist` and `recover`. Also implement a failure-injecting variant that returns `Failure` on demand.
- [ ] **7.3** Test `Serializer` round-trip: serialize then deserialize returns the original value.
- [ ] **7.4** Test `Persistence.persist(actor)` on-demand: build an actor with state, a behavior, lifecycle behaviors, tags, and messages in the queue; call `persist`; verify the stored `ActorData` has all fields populated correctly.
- [ ] **7.5** Test `Persistence.recover(actorId)`: persist an actor, then recover it; verify the recovered actor has the same state, same behavior stack, same tags, and can process messages.
- [ ] **7.6** Test round-trip: build actor → persist → recover → verify recovered actor behaves identically (send it a message, check the response).
- [ ] **7.7** Test on-close trigger: build an actor with `persistOnClose = true`, close it, verify `ActorData` was stored.
- [ ] **7.8** Test recovery with missing behavior ids: persist an actor, unregister a behavior from `Behaviors`, then recover — verify the behavior is skipped and a warning is logged.
- [ ] **7.9** Test recovery with corrupted data: make `Persist.recover` return malformed `ActorData` (e.g., invalid state string) — verify `Failure` is returned.
- [ ] **7.10** Test recovery when no data exists: `Persist.recover` returns `Success(None)` — verify `Persistence.recover` returns `Success(None)`.
- [ ] **7.11** Test heartbeat persistence: persist an actor with `Linear` heartbeat, recover, verify the heartbeat is restored. Repeat with a `CustomLinear` strategy registered in `HeartBeats`.
- [ ] **7.12** Test that pending ask promises are dropped: enqueue an ask (with a promise), persist, recover — verify the recovered actor's message queue has the message but no promise attached.
- [ ] **7.13** Test that `sysMsgs` are NOT persisted: send system messages, persist, verify `ActorData` has no trace of them.
- [ ] **7.14** Test `HeartBeats` registry: register, get, unregister, duplicate id rejection.
- [ ] **7.15** Test `Persistence` singleton: `set`, `reset`, default no-op behavior when unset.

### Phase 8: Documentation updates

- [ ] **8.1** Add Scaladoc to all new public types (`Serializer`, `Persist`, `ActorData`, `Persistence`, `HeartBeats`) following the existing style in the codebase.
- [ ] **8.2** Update this `Persistence.md` file: mark completed TODO items, add implementation notes for any deviations from the original spec, and record any vulnerabilities or bugs found during implementation.
- [ ] **8.3** If `ActorData` or the recovery process changes during implementation, run `tools/doc-refs` to verify all `File.scala:NNN` references in markdown files are still accurate.

### Open questions / decisions to make during implementation

- [ ] **Q.1** Behavior stack order: when persisting `mutable.Stack[PBehId]`, do we serialize top-first or bottom-first? Recovery must reverse consistently. Recommendation: persist bottom-first (oldest at head of list), so recovery is a simple `foreach(push)`.
- [ ] **Q.2** Heartbeat serialization: direct duration serialization (option a) vs. registry-only (option b) for `Linear`/`Reactive`. See step 3.2.
- [ ] **Q.3** On-close persist failure: abort shutdown or log-and-continue? See step 4.2. Recommendation: log-and-continue.
- [ ] **Q.4** Missing behavior ids during recovery: skip with warning, or fail the entire recovery? See step 5.2. Recommendation: skip with warning — partial recovery is better than none.
- [ ] **Q.5** Should `ActorData` include a version field for future schema evolution? Recommendation: yes, add `version: Int` as the first field, defaulting to `1`.
- [ ] **Q.6** Should the `tags` field persist custom `ActorTag` implementations? The `ActorTag` trait is not sealed — users can define their own tags. On recovery, only the built-in tags (`Log`, `Stats`, `System`, `Child`) can be reconstructed by name. Custom tags would need a registry similar to `HeartBeats`. Recommendation: for v1, persist only built-in tag names and document the limitation.
