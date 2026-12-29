<!-- vibe-session: 854dfc5e-8e01-8b55-a936-5c0b7ac06295 -->
# Persistence — Vulnerabilities & Performance Review

A review of the persistence feature (Phases 0–7) against the code in `Persistence.scala`,
`HeartBeatStrategy.scala`, `HeartBeatId.scala`, `BaseActor.scala`, `BehaviorRegistry.scala`,
`ActorBuilder.scala`, `ActorTag.scala`, and the lifecycle traits (`Initializable.scala`,
`Pausable.scala`, `CanBeClosed.scala`, `MutableActor.scala`).

Findings are ordered by severity. Findings 1–6 and 8 are **fixed** (see their sections for the
fix records); finding 7 is **accepted** (no action), and findings 9–10 are **deferred** to
Persistence v2.

> **Currency note:** finding bodies quote and describe the code as it was before each fix
> (snippet labels marked "before the fix"); the **Fix record** in each section describes the
> current state.

---

## Vulnerabilities

### 1. Torn snapshot in `toActorData` — cross-field race (HIGH) — FIXED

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

**Fix record (implemented):** `BaseActor.toActorData` now pauses the actor around the
snapshot and unpauses it after, via the public `pause()`/`unpause()` — so user `onPause`/
`onUnpause` behaviors fire around every snapshot. The wrap lives in `toActorData`, not in
`persistSnapshot()`: both persist paths (on-demand `Persistence.persist(actor)` and on-close
`shutdown()`) converge on `toActorData`, while `persistSnapshot()` runs only from
`shutdown()` after `closed` is set, where `pause()` refuses to run — a wrap there would be
dead code. The pause is skipped when the actor is already paused (a pause taken by someone
else is not lifted) or closed (processing has already stopped); a failed pause is logged and
the snapshot is taken anyway (best effort). Once paused, the beat thread polls no new
messages (`processRegularMessages` checks `isPaused` before each poll), so `state` and
`messages` are captured at the same point in time. The backend write happens after
`toActorData` returns — the `ActorData` is immutable by then and needs no quiesce.

**Residual limitation (accepted):** a message already in flight when the pause lands can
still be processed mid-snapshot, and system messages are still processed while paused.
Waiting for in-flight processing was rejected: it self-deadlocks when persist is called from
inside a behavior (the beat thread would wait on its own `isProcessing` flag). Fully closing
the race would need state and messages captured under a common lock. Covered by four tests in
`PersistenceSpec` (pause/snapshot/unpause ordering, already-paused actor untouched, on-close
path does not pause, pause-failure best effort).

### 2. Custom heartbeat silently lost when `BaseActor` is constructed directly (HIGH) — FIXED

`BaseActor`'s constructor takes `heartbeat: HeartBeatStrategy` directly. A user can write
`new BaseActor[Msg, State](id, state, CustomLinear(f))` — bypassing `ActorBuilder.withHeartbeat`
which registers the strategy. At persist time, `heartbeat.toId` calls `HeartBeatStrategy.idOf`
which scans the registry, doesn't find the strategy, and returns `HeartBeatId.Empty`. The
persisted `ActorData.heartbeatId` is empty. On recovery, `get("")` returns `None` →
falls back to `defBeat` with a warning. **The custom heartbeat is silently replaced by the
default.** The actor works fine at runtime with its custom strategy; only the persisted
snapshot loses it.

**Possible fix:** register the strategy in the `BaseActor` constructor (or in `toActorData`)
if it is custom and not already registered; or document that direct construction is not
supported and steer users to `ActorBuilder`.

**Fix record (implemented):** three parts, closing the path both by registration and by
construction:

1. `Actor.apply` registers a custom strategy (`if (beat.isCustom) HeartBeatStrategy.register(beat)`)
   before constructing; `Actor.serial` and the `Unit`-state overloads delegate to it, so all
   factory paths are covered. `register(strategy)` is idempotent for an equal strategy (it
   checks `idOf` first), so repeated applies do not grow the registry.
2. `ActorSystem.apply` got the same one-line registration — it had the identical gap, and since
   `ActorSystem`'s own constructor is `private`, its apply methods are the only way users
   create systems.
3. The `BaseActor` constructor is now `private[actors]`: direct construction outside the
   `actors` package is a compile error (verified with `tools/probe` — "constructor BaseActor
   cannot be accessed ... from package example"), so the vulnerable path is closed by
   construction. All internal construction sites (`Actor.apply`, `ActorBuilder`, `LogActor`,
   `ActorSystem`) live inside the package and are unaffected.

**Caveats (accepted):** package-private is a convention boundary, not a hard one — code that
declares itself in package `io.github.makingthematrix.signals3.actors` can still construct
`BaseActor` directly (the same boundary the codebase's other `private[actors]` members rely
on). Registered strategies stay in the registry for the JVM lifetime unless explicitly
unregistered. Covered by two tests in `PersistenceSpec` (`Actor.apply` persist/recover
round-trip; `ActorSystem.apply` persist), each proven to fail without its respective fix.

### 3. `onPauseFailed` deterministic-id fix still captures the original actor's closure (MEDIUM-HIGH) — FIXED

`BaseActor.scala` constructor (before the fix):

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
temporary ids.

**Possible fix:** don't register this handler in the constructor; instead resolve it lazily
or re-register (overwrite) on recovery. Or use a registry that supports replacement.

**Fix record (implemented):** the deterministic-id approach was abandoned entirely in favor of
the temporary-behaviors redesign. `BehaviorRegistry`'s `oneshots` set became `temporary`: a run
of an event never unregisters anything (recurring events like pause/beat fire many times), and
`reset()` unregisters the temporary ids from `Behaviors` — called by the lifecycle owner on
close/shutdown. All sugar methods (`onPauseFailed`, `onInit`, `onClose`, `onBeat` and their
`*Failed` counterparts, in `Pausable`/`CanBeClosed`/`Initializable`/`MutableActor`) register via
`addTemporary`/`addTemporaryFail` under a freshly generated id per registration, and
`BaseActor`'s constructor registers its internal `onPauseFailed` handler through that sugar.
Every actor instance — the original and each recovery — therefore gets its own id and its own
closure: no shared id, no discarded registration, no cross-actor capture. Temporary ids are
also excluded from persistence snapshots (`ids`/`failIds` filter on `temporary.contains`), and
shutdown unregisters them from `Behaviors`, so nothing accumulates across recovery cycles.
Rejected alternatives, recorded for the record: global replace-on-duplicate registration
(breaks the global id-uniqueness rule, enables silent id hijacking, and breaks the keep-first
tests) and shutdown-time unregister of the deterministic id (rests on an unenforced unique-id
premise — recovered actors have no system, and `Persistence.recover` can run while the original
is alive). Covered by the accumulation test in `PersistenceSpec` (0 persisted internal
`onPauseFailed`/`onCloseFailed` ids across recovery cycles).

### 4. No input validation on `ActorData` from the `Persist` backend (MEDIUM) — FIXED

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

**Fix record (implemented, first two bullets per maintainer decision):** `Persistence.recover`
now validates the fetched `ActorData` before recovery touches it, via a private `validate`
helper: an id mismatch with the requested actor → `Failure(ValidationException)`; an
unsupported schema version → `Failure(ValidationException)`. The supported version is
`ActorData.CurrentVersion` (1), a new companion constant also used as the field default;
`@unused` was removed from `version`. The other two bullets: `behaviorStack` duplicates are
**accepted by design** (maintainer decision — the stack is rebuilt as persisted); the `onBeat`
cast bullet was **already fixed** — `ActorData.onBeat` is `Set[TBehId]` and no cast remains.
Covered by two new `PersistenceSpec` tests (id mismatch, unsupported version), each proven to
fail with validation disabled — pre-fix recovery succeeded, building an actor with the wrong
id. Deeper field validation (id formats) remains deferred.

### 5. Fragile `asInstanceOf[BaseActor[Msg, State]]` cast in `recoverFromData` (MEDIUM) — FIXED

`Persistence.scala` (before the fix):

```scala
val baseActor = actor.asInstanceOf[BaseActor[Msg, State]]
```

`ActorBuilder.build()` returned `Actor[Msg, State] & Closeable & Pausable` (before the fix).
The cast assumed the builder always produced a `BaseActor`. If `ActorBuilder` is ever extended to produce a
different `Actor` implementation (e.g., a remote proxy for v2 system-wide recovery), this
throws `ClassCastException`. The `Try` wrapper catches it, but the error message would be
misleading.

**Possible fix:** have `ActorBuilder.build` return `BaseActor` directly, or add a
`buildBaseActor` variant for internal use.

**Fix record (implemented):** `ActorBuilder.build` (and the private `buildActor`) now return
`BaseActor[Msg, State]` directly, and `recoverFromData` uses the built actor with no cast.
To make the return type truthful, the `BaseActor` constructor went from `protected[actors]`
back to `private[actors]` — package-private construction also blocks subclassing outside the
`actors` package, so `BaseActor` has no external subclasses. Verified with `tools/probe`: an
external `class Evil extends BaseActor[...]` fails with "constructor BaseActor cannot be
accessed", while existing code assigning `build()` to the old intersection type
`Actor[Msg, State] & Closeable & Pausable` still compiles (`BaseActor` is a subtype), so no
tests needed changes. `ActorSystem` (which extends `BaseActor`, same package) is unaffected;
its special case is deferred to Persistence v2 per the maintainer.

### 6. Stale Scaladoc on `Persist.recover` (LOW) — FIXED

`Persistence.scala` (before the fix):

```scala
/** Loads the snapshot for the given actor id, or `None` if none exists. */
def recover(actorId: ActorId): Try[ActorData]
```

The Scaladoc says "or `None`" but the return type is `Try[ActorData]` — the `Option` was
removed in the Phase 4 breaking change. "Not found" is now `Failure(InvalidIdException)`.

**Fix:** update the Scaladoc.

**Fix record (implemented):** the `Persist.recover` scaladoc now reads "Loads the snapshot for
the given actor id, or `Failure(Actor.InvalidIdException)` if none exists" — matching the
`Try[ActorData]` return type and the Phase 4 breaking change. The object-level
`Persistence.recover` scaladoc had already been fixed in Phase 7.1; the trait method's
one-line doc was the one missed. No code changed.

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

**Disposition (maintainer decision):** no action — `idOf` is called rarely (only on persist
with a custom strategy), so the O(n) scan under lock is accepted.

### 8. `inline` on `BehaviorRegistry.ids`/`failIds` and trait accessors — code bloat (MEDIUM) — FIXED

`BehaviorRegistry.scala` (before the fix):

```scala
inline def ids: Set[BehId | TBehId] = behs.asScala.toSet.filterNot(temporary.contains)
```

This does real work: O(n) collection copy + O(n) filter. Marked `inline`, the entire body is
duplicated at every call site. `BaseActor.toActorData` calls 10 such accessors (5 registries
× ids+failIds), each chaining through `protected inline def` in the traits → `inline def` in
`BehaviorRegistry`. The bytecode of `toActorData` contains 10 full copies of the copy-and-filter
logic. `inline` provides zero benefit here — these are not simple getters.

**Fix:** remove `inline` from `BehaviorRegistry.ids`/`failIds` and the trait accessors
(`onInitIds`, `onPauseIds`, etc.).

**Fix record (implemented):** `inline` removed from all 12 accessors — `BehaviorRegistry.ids`/
`failIds` and the ten trait accessors (`onInitIds`/`onInitFailIds`, `onPauseIds`/
`onPauseFailIds`, `onUnpauseIds`/`onUnpauseFailIds`, `onCloseIds`/`onCloseFailIds`,
`onBeatIds`/`onBeatFailIds` in `CanBeInitialized`, `CanBePaused`, `CanBeClosed`,
`MutableActor`). The copy-and-filter logic is now emitted once per method instead of being
duplicated at every call site in `toActorData`. No behavior change; full suite green.
Related pattern noticed but left untouched (not part of this finding): `BaseActor`'s private
`inline def behaviorStackIds`/`pendingMessages` do the same collection-copy work.

### 9. `toActorData` serializes all pending messages on every call (LOW)

For an actor with a large message backlog, every `Persistence.persist(actor)` call serializes
the entire queue. On-demand persist called frequently (e.g., periodic checkpointing) would
repeatedly serialize the same messages. No incremental or differential snapshot mechanism
exists.

**Possible fix (v2):** track a "dirty" flag or message-queue high-water mark to avoid
re-serializing unchanged messages.

**Disposition (maintainer decision):** deferred — to be dealt with in Persistence v2.

### 10. `ActorBuilder` copy-on-every-call during recovery (LOW)

`recoverFromData` chains ~15 builder methods (`withId`, `withHeartbeatId`, `withTags`,
`addOnInits`, `addOnInitFailedIds`, ...), each creating a new `ActorBuilder` instance via
`copy` (22 fields). 15+ intermediate objects are allocated and discarded. Inherent to the
immutable builder pattern and acceptable for a cold path, but worth noting.

**Disposition (maintainer decision):** deferred — to be dealt with in Persistence v2.

---

## Summary Table

| #  | Issue                                                        | Severity      | Type          |
|----|--------------------------------------------------------------|---------------|---------------|
| 1  | Torn snapshot: state/messages cross-field race — **FIXED**    | HIGH          | Vulnerability |
| 2  | Custom heartbeat lost when BaseActor constructed directly — **FIXED** | HIGH          | Vulnerability |
| 3  | `onPauseFailed` closure captures original actor on recovery — **FIXED** | MEDIUM-HIGH   | Vulnerability |
| 4  | No `ActorData` input validation from backend — **FIXED** (id + version) | MEDIUM        | Vulnerability |
| 5  | Fragile `asInstanceOf[BaseActor]` cast — **FIXED**           | MEDIUM        | Vulnerability |
| 6  | Stale Scaladoc on `Persist.recover` — **FIXED**             | LOW           | Documentation |
| 7  | `idOf` O(n) scan under lock — accepted (rarely called)      | MEDIUM        | Performance   |
| 8  | `inline` on non-trivial accessors — **FIXED**               | MEDIUM        | Performance   |
| 9  | All messages re-serialized on every persist — deferred to v2 | LOW           | Performance   |
| 10 | Builder copy chain during recovery — deferred to v2         | LOW           | Performance   |
