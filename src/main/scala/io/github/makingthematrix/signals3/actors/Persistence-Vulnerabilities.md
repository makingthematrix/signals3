# Persistence — Vulnerabilities & Performance Review

A review of the persistence feature (Phases 0–7) against the code in `Persistence.scala`,
`HeartBeatStrategy.scala`, `HeartBeatId.scala`, `BaseActor.scala`, `BehaviorRegistry.scala`,
`ActorBuilder.scala`, `ActorTag.scala`, and the lifecycle traits (`Initializable.scala`,
`Pausable.scala`, `CanBeClosed.scala`, `MutableActor.scala`).

Findings are ordered by severity. None have been fixed yet — this is the analysis only.

---

## Vulnerabilities

### 1. Torn snapshot in `toActorData` — cross-field race (HIGH)

`BaseActor.toActorData` reads `_state`, `behaviorStack`, `msgs`, `children`, and all registry
ids **independently, with no coordination**. If a message is being processed concurrently on
the beat thread:

- `_state` may reflect a message already processed, while `msgs` still contains that same
  message (not yet polled) → on recovery the message is **re-processed, double-applying its
  effect**
- Or `_state` may not yet reflect a message already polled from `msgs` → on recovery the
  message is **lost**

The comment on `pendingMessages` acknowledges weak consistency ("may miss a message arriving
concurrently") but the cross-field inconsistency between `state` and `messages` is more
serious — it can silently corrupt recovered state. The snapshot is only safe when the actor
is quiescent.

**Possible fix:** pause the actor (or otherwise quiesce the beat thread) before snapshotting,
or capture state and messages under a common lock.

### 2. Custom heartbeat silently lost when `BaseActor` is constructed directly (HIGH)

`BaseActor`'s constructor takes `heartbeat: HeartBeatStrategy` directly. A user can write
`new BaseActor[Msg, State](id, state, CustomLinear(f))` — bypassing `ActorBuilder.withHeartbeat`
which registers the strategy. At persist time, `heartbeat.toId` calls `HeartBeatStrategy.idOf`
which scans the registry, doesn't find the strategy, and returns `HeartBeatId.Empty`. The
persisted `ActorData.heartbeatId` is empty. On recovery, `strategyOf("")` returns `None` →
falls back to `defBeat` with a warning. **The custom heartbeat is silently replaced by the
default.** The actor works fine at runtime with its custom strategy; only the persisted
snapshot loses it.

**Possible fix:** register the strategy in the `BaseActor` constructor (or in `toActorData`)
if it is custom and not already registered; or document that direct construction is not
supported and steer users to `ActorBuilder`.

### 3. `onPauseFailed` deterministic-id fix still captures the original actor's closure (MEDIUM-HIGH)

`BaseActor.scala` constructor:

```scala
Behaviors.registerFail(
  s"fail-onpause-for-$id".fail -> { t => logError(s"Failed to pause actor $id: ...", t, tryFallback = true) },
)
onPauseFailedId(s"fail-onpause-for-$id".fail)
```

The lambda captures `this` (the actor instance). `Behaviors.registerFail` returns `false`
without overwriting when the id is already taken (`Behaviors.scala`). On recovery:

1. The recovered actor's constructor calls `registerFail("fail-onpause-for-foo", closureB)`
   → returns `false`, `closureB` is **discarded**
2. `onPauseFailedId("fail-onpause-for-foo")` attaches the id → resolves to **closureA**
   (the original, now-closed actor)

When the recovered actor fails to pause, the *original* actor's `logError` runs. In practice
the log output looks correct (same id string, falls back to `Logger.error` directly since the
original is closed), but the closure belongs to a dead actor. If the original actor had a
different `system` or the fallback logic changes, this breaks. The deterministic-id fix solved
accumulation but not the cross-actor capture — the same class of bug that was fixed for
one-shot ids.

**Possible fix:** don't register this handler in the constructor; instead resolve it lazily
or re-register (overwrite) on recovery. Or use a registry that supports replacement.

### 4. No input validation on `ActorData` from the `Persist` backend (MEDIUM)

`ActorData` is a public `final case class`. A `Persist` implementation reads it from storage
(JSON, database, file) and returns it. `recoverFromData` handles some corruption (unregistered
behavior ids skipped, malformed state → `Failure`), but:

- No check that `data.id` matches the requested `actorId` — a backend returning the wrong
  actor's data is silently accepted
- The `version` field is never checked — a future schema version would be silently
  misinterpreted
- A `behaviorStack` with duplicate ids pushes duplicates onto the recovered stack
- `data.onBeat.map(_.asInstanceOf[TBehId])` (`Persistence.scala`) bypasses the type system —
  since `BehId` and `TBehId` are both `String` at runtime, a corrupted `ActorData` with
  `BehId` values in `onBeat` casts silently

**Possible fix:** add a `validate` step at the start of `recoverFromData` — check `data.id`,
check `version`, deduplicate `behaviorStack`, verify id formats.

### 5. Fragile `asInstanceOf[BaseActor[Msg, State]]` cast in `recoverFromData` (MEDIUM)

`Persistence.scala`:

```scala
val baseActor = actor.asInstanceOf[BaseActor[Msg, State]]
```

`ActorBuilder.build()` returns `Actor[Msg, State] & Closeable & Pausable`. The cast assumes
the builder always produces a `BaseActor`. If `ActorBuilder` is ever extended to produce a
different `Actor` implementation (e.g., a remote proxy for v2 system-wide recovery), this
throws `ClassCastException`. The `Try` wrapper catches it, but the error message would be
misleading.

**Possible fix:** have `ActorBuilder.build` return `BaseActor` directly, or add a
`buildBaseActor` variant for internal use.

### 6. Stale Scaladoc on `Persist.recover` (LOW)

`Persistence.scala`:

```scala
/** Loads the snapshot for the given actor id, or `None` if none exists. */
def recover(actorId: ActorId): Try[ActorData]
```

The Scaladoc says "or `None`" but the return type is `Try[ActorData]` — the `Option` was
removed in the Phase 4 breaking change. "Not found" is now `Failure(InvalidIdException)`.

**Fix:** update the Scaladoc.

---

## Performance

### 7. `HeartBeatStrategy.idOf` — O(n) scan under lock on every persist (MEDIUM)

`HeartBeatStrategy.scala`: for `CustomLinear`/`CustomReactive`, `idOf` does:

```scala
lock.synchronized {
  strategies.asScala.find { case (_, v) => v == custom }.map(_._1).getOrElse(HeartBeatId.Empty)
}
```

This is a **linear scan of the entire registry while holding the lock**, called from
`toActorData` on every persist. With many registered custom strategies, this blocks all other
registry operations (register, unregister, get) for the duration of the scan.

**Possible fix:** maintain a reverse map (e.g., `IdentityHashMap[strategy, id]`) so `idOf` is
O(1), or store the id alongside the strategy at registration time.

### 8. `inline` on `BehaviorRegistry.ids`/`failIds` and trait accessors — code bloat (MEDIUM)

`BehaviorRegistry.scala`:

```scala
inline def ids: Set[BehId | TBehId] = behs.asScala.toSet.filterNot(oneshots.contains)
```

This does real work: O(n) collection copy + O(n) filter. Marked `inline`, the entire body is
duplicated at every call site. `BaseActor.toActorData` calls 10 such accessors (5 registries
× ids+failIds), each chaining through `protected inline def` in the traits → `inline def` in
`BehaviorRegistry`. The bytecode of `toActorData` contains 10 full copies of the copy-and-filter
logic. `inline` provides zero benefit here — these are not simple getters.

**Fix:** remove `inline` from `BehaviorRegistry.ids`/`failIds` and the trait accessors
(`onInitIds`, `onPauseIds`, etc.).

### 9. `toActorData` serializes all pending messages on every call (LOW)

For an actor with a large message backlog, every `Persistence.persist(actor)` call serializes
the entire queue. On-demand persist called frequently (e.g., periodic checkpointing) would
repeatedly serialize the same messages. No incremental or differential snapshot mechanism
exists.

**Possible fix (v2):** track a "dirty" flag or message-queue high-water mark to avoid
re-serializing unchanged messages.

### 10. `ActorBuilder` copy-on-every-call during recovery (LOW)

`recoverFromData` chains ~15 builder methods (`withId`, `withHeartbeatId`, `withTags`,
`addOnInits`, `addOnInitFailedIds`, ...), each creating a new `ActorBuilder` instance via
`copy` (22 fields). 15+ intermediate objects are allocated and discarded. Inherent to the
immutable builder pattern and acceptable for a cold path, but worth noting.

---

## Summary Table

| #  | Issue                                                        | Severity      | Type          |
|----|--------------------------------------------------------------|---------------|---------------|
| 1  | Torn snapshot: state/messages cross-field race               | HIGH          | Vulnerability |
| 2  | Custom heartbeat lost when BaseActor constructed directly    | HIGH          | Vulnerability |
| 3  | `onPauseFailed` closure captures original actor on recovery  | MEDIUM-HIGH   | Vulnerability |
| 4  | No `ActorData` input validation from backend                 | MEDIUM        | Vulnerability |
| 5  | Fragile `asInstanceOf[BaseActor]` cast                       | MEDIUM        | Vulnerability |
| 6  | Stale Scaladoc on `Persist.recover`                          | LOW           | Documentation |
| 7  | `idOf` O(n) scan under lock                                  | MEDIUM        | Performance   |
| 8  | `inline` on non-trivial accessors — code bloat               | MEDIUM        | Performance   |
| 9  | All messages re-serialized on every persist                  | LOW           | Performance   |
| 10 | Builder copy chain during recovery                           | LOW           | Performance   |
