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

The remaining part of the document is intentionally left to be created and modified by the AI agent. It should contain the TODO list, implementation notes, found vulnerabilities and bugs, as well as the history of the work on the feature.
