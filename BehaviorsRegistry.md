# Behaviors Registry — Vulnerability Review

Analysis of the `Behaviors` object and its users (branch `actors`, HEAD `0497046` "Better unregistering of no more used behaviors",
which includes the PBeh composition API from `70f8fb6` "Behaviors compositions").

> **Currency note (added during the temporary-behaviors redesign):** this is a historical review
> (HEAD `0497046`). The "one-shot" mechanism it describes was later renamed to **temporary**
> (`oneshots` → `temporary`, `addOneShot`/`addFailOneShot` → `addTemporary`/`addTemporaryFail`)
> and its semantics changed: a run of an event never unregisters anything — temporary ids are
> unregistered from `Behaviors` only by `reset()`, when the lifecycle owner cleans up
> (close/shutdown). Passages below describe the design as it was at review time; present-tense
> claims have been updated where they would mislead. The actor implementation class was also
> renamed since (`ActorImpl` → `BaseActor`); remaining `ActorImpl` mentions below are historical.
> The authoritative description of the current semantics is the `BehaviorRegistry.scala` scaladoc.

The review covered:

- `Behaviors.scala` — the four global registries (`behs`, `fails`, `pbehs`, `tbehs`), the `PBeh`/`TBeh` objects and their
  composition methods (`or`, `and`, `orElseId`, `andThenId`, the extensions), and `reset()`;
- `priv/BehaviorRegistry.scala` — the per-event registry with the new one-shot cleanup;
- `CanBeClosed`, `CanBeInitialized` — the lifecycle sugar, now always one-shot;
- `actors/ActorImpl`, `actors/ActorBuilder`, `actors/Actor` — registration and dispatch call sites;
- `generators/CloseableGenerator*`, `priv/Closeability` — the new reset-on-close cleanup;
- `IdGenerator` — id generation.

The two concurrency findings were **reproduced empirically** with a stress test run against the real API
(8 threads, 160,000 generated-id registrations + 500 rounds of same-id registration races; the smoke was
temporary and is not part of the tree).

---

## CRITICAL — the global registries are not thread-safe, and they lose data in normal use

`Behaviors` stores all four kinds of behaviors in `scala.collection.mutable.HashMap`s with no synchronization:

```scala
private val behs  = mutable.HashMap[String, () => Any]()
private val fails = mutable.HashMap[String, Throwable => Any]()
private val pbehs = mutable.HashMap[String, AnyPF]()
private val tbehs = mutable.HashMap[String, AnyTF]()
```

Concurrent mutation of a `mutable.HashMap` is undefined behavior: entries are lost, and concurrent resizes can
throw or produce inconsistent state.

**Reproduced, two ways:**

1. **Registration storm** — 8 threads x 20,000 `registerF(() => (), prefix)` calls with concurrent
   `isRegistered` lookups: **13,647 of 160,000 registrations silently lost (8.5%)**.
2. **Explicit-id race** — two threads registering different functions under the *same* id, 500 rounds
   (synchronized start per round): **in 22 rounds BOTH registrations returned `true`** — a lost update where
   one function silently overwrote the other and both callers believe their function is registered.

**Why this is the main use case, not an edge case.** `Behaviors` is a global singleton *written* from user and
builder threads (`ActorBuilder.setBehaviorPF` and every `with*F`/`addOn*F` sugar, `BehaviorRegistry.addTemporary`
behind every stream lifecycle registration, `Actor.apply`) and *read* on every actor's dispatch thread for every
message processed. Any multi-threaded application using actors or streams hits these maps concurrently.

**Impact.** A lost registration means an id that resolves to nothing. By the missing-id policy (D2: silent no-op)
this produces *no error anywhere*: an actor silently stops handling messages (every dispatch yields `NoResponse`
for asks and drops bangs), a stream's `onClose` silently never runs. The explicit-id race additionally breaks the
documented contract "registering with a taken id fails and keeps the original" — under the race the original is
silently replaced and both callers get `true`.

**Fix (small and contained):**

- back the four registries with `java.util.concurrent.ConcurrentHashMap`;
- make registration `map.putIfAbsent(id, f) == null` — this both replaces the `isRegistered` check-then-act
  (`registerBeh`/`registerPBeh`/`registerTBeh`/`registerFail`) and closes the TOCTOU window, since the
  uniqueness check and the insert become one atomic step;
- `unregister` and `isRegistered` translate directly (`remove`, `containsKey`).

The same exposure exists at a smaller scale in `priv.BehaviorRegistry`: the per-event `mutable.HashSet`s
(`behs`, `fails`, `temporary`) are mutated by `AddOn*`/`Remove*` system messages and user code while the event
itself iterates them on the object's thread. `Collections.newSetFromMap(new ConcurrentHashMap())` — or a
documented single-threaded registration rule — would close it.

---

## HIGH — behavior ids are unscoped capabilities (type confusion and cross-actor invocation)

Two accepted-design decisions combine into the largest *design-level* exposure:

1. **Unchecked casts at retrieval.** `getPBeh[Msg, State]`/`getTBeh[Msg, State]` restore type parameters by a
   blind `asInstanceOf`; the library trusts that whoever retrieves an id asks for the same types it was
   registered with (documented in the scaladoc, decision D6: type-safety hardening deferred).

   **ADDRESSED:** both `PBeh` and `TBeh` now store the `ClassTag`s of their message and state types at
   registration and verify them at retrieval - a behavior registered with different types is not returned
   (`None`) instead of being cast blindly and crashing later. Retrieval methods (`getPBeh`/`getTBeh`,
   `registerPBeh`/`registerTBeh`, the sugar, the `PBeh` composition methods, and the extensions) take
   `ClassTag[Msg]`/`ClassTag[State]` using clauses; `Actor`/`ActorImpl`/`ActorBuilder` carry the tags as
   context bounds, so concrete-typed user code is unchanged. A wrong-typed behavior id attached to an actor
   is now the documented silent skip. Known limit: `ClassTag` captures only the top-level class, so
   differently parameterized generic message/state types (e.g. `List[String]` vs `List[Int]`) cannot be
   distinguished.
2. **Named dispatch without scoping.** A message with a behavior id resolves *any* id registered in the whole
   JVM, with no attachment or ownership check. This works through `actor ? ("id" -> msg)`, `tell(msg, id)`,
   path-based `ask(msg, path, id)` — and across systems, via `RemoteActorRef` (exercised by
   ActorSystemRemoteSpec "behavior ids are honored through a RemoteActorRef and through path-based routing").

   **ADDRESSED (commit `c4f3290` "removing forced handling of a message by an unregistered behavior"):**
   rather than scoping the named dispatch, the whole channel was removed. `behId` is gone from `ask`/`tell`/
   `!`/`?` (including the tuple overloads), from `MsgEntry`, and from `Requeue`; every message is handled by
   the actor's current behavior only. This kills the arbitrary-behavior invocation and the cross-type
   confusion through the message channel — including for remote peers. Residual surface of the same class
   (much softer): a remote peer that can send *system* messages can still push `SystemMsg.SetBehavior(pbehId)`
   with any id registered in the target JVM and then send messages to it; the id must be known and valid,
   and only pbehs are reachable this way. If remote peers are ever untrusted, restricting which system
   messages a remote system may deliver would be the next step.

Consequences:

- Any actor that can reach another actor — **including a remote actor system peer** — can invoke any registered
  partial behavior with an arbitrary message payload. Ids are plain strings: no namespace, no owner, no
  capability check. If a remote system is ever treated as a trust boundary, this is an
  arbitrary-behavior-invocation primitive.
- Retrieving an id with the wrong type parameters fails only at invocation time, deep inside dispatch, with
  `MatchError`/`ClassCastException` — never rejected at the boundary.

**Possible mitigations (when returning to D6):** store `ClassTag[Msg]`/`ClassTag[State]` (or a `TypeTest`) at
registration and verify it in `getPBeh`/`getTBeh`; scope named dispatch to ids on the actor's behavior stack;
or namespace ids per actor system.

---

## MEDIUM

1. **`registerF`/`registerPF`/`registerTF`/`registerFailCase` discard the registration result.**
   `IdGenerator.generate(prefix).tap { id => registerBeh(id -> f) }` ignores the `Boolean`. **RESOLVED
   (no action needed):** the generated ids embed a fresh UUID, so a registration under a generated id cannot
   fail - the discarded `Boolean` is provably always `true` (and with the registries thread-safe, the
   former race path is closed as well). Explicit ids are registered through the `Option`-returning
   `register` methods, which do report collisions.

2. **`BehaviorRegistry.run` catches `Throwable`.** `OutOfMemoryError`, `LinkageError`, and
   `InterruptedException` all flow into user failure handlers. Additionally, if a *failure handler itself*
   throws, the exception escapes `run()` entirely — into `close()`/`closeAndCheck()` and from there into
   whatever thread runs the close. Catch `scala.util.control.NonFatal`, and wrap the fail handlers in their
   own try.

   **ADDRESSED:** both `run` variants catch only `NonFatal` — fatals propagate to the caller, the failure
   handlers are not run, and the temporary ids stay untouched (the event can be retried once the JVM is
   healthy). Every failure handler is invoked through a shared private `runFails`, guarded individually:
   a handler throwing a non-fatal exception is reported (println, consistent with the library's convention)
   and the remaining handlers still run; a handler's fatal propagates. Smoke-verified: a throwing fail
   handler does not stop the other handlers; a fatal from a behavior propagates out of `run` with the fail
   handlers skipped; the retry after the fatal runs the kept temporaries; a failure with no handlers still
   reports `false`. Full suite green (one known-flaky ActorSpec ordering test failed once, passed on rerun).

3. **Silent no-op on missing ids + remote dispatch = unobservable misconfiguration.** A stale or mistyped id
   referenced from a behavior stack, lifecycle set, or remote message produces no observable failure. At
   minimum a debug-level reporting hook would make these diagnosable in production.

   **ADDRESSED (lifecycle sets):** `BehaviorRegistry.run` now reports an attached id which resolves to
   nothing at event time (`println`, the library's current logging channel) and removes it from the
   registry - the report fires once and the dead id does not linger. Exposed by a unit test
   ("a close behavior whose id is no longer registered at close time is reported (MEDIUM 3)" in ActorSpec)
   which failed while the bug was present. Two companion fixes: the one-shot cleanup now also removes the
   consumed ids from the registry sets (they used to linger in `behs`/`fails` and trigger spurious stale-id
   reports on the second run of the event), and the registry class scaladoc documents the policy.
   *[Currency note: the consume-on-run cleanup described here was later replaced by the temporary-behaviors
   redesign — a run never removes ids; `reset()` clears the sets and unregisters the temporaries from
   `Behaviors`.]*
   Remaining silent no-ops: none in the lifecycle path. The actor-variant report distinguishes the two
   causes ("was either wrong-typed or unregistered"), a stale `Fail` id is reported and removed by
   `runFails` with the same self-healing, and the double `runOnClose(this)` in `ActorImpl.shutdown`
   (close behaviors ran twice on a successful close - pre-existing) was removed. `run`'s scaladoc
   documents the report-and-remove policy.

---

## LOW

1. **`Behaviors.reset()` is a public, JVM-global wipe.** One accidental call in production silently disables
   every actor and stream in the process (every id resolves to nothing). Document it as test-only, or guard
   it behind an explicit opt-in. **RESOLVED:** `reset` is now `private[signals3]` with a test-only marker —
   external code cannot call it anymore.

2. **println-only diagnostics.** Collisions, invalid ids in composition, and similar conditions are reported
   only to stdout — invisible under production logging setups, no stack traces. (Also a typo in the current
   message: `PBeh.getvalidPBeh, invalid PBeh ids: ...`.) A tiny logging hook or returning richer failures
   would cover this. **DEFERRED by decision:** the project stays on println for now; all error/warning
   reporting will move to `LogActor` when it is implemented - until then new diagnostics keep using println.

3. **Memory gaps in the (otherwise well-built) temporary cleanup.** The scheme is safe by construction:
   only generated, UUID-based ids are ever auto-unregistered, and `remove()` checks `temporary` membership
   first, so ids the user shares between objects are never touched. Remaining gaps:
   - an actor closed **before** initialization leaks its `onInit` temporary registrations forever — the new
     close path resets pause/unpause/beat but not init. **RESOLVED:** the close path now also calls
     `resetOnInit()` and `resetOnClose()`, still only after a *successful* close (a failed close keeps the
     temporaries so the retry works, and shared `addId`s are never unregistered by the reset). Note: the same
     pre-init gap technically remains for the generators (their `closeAndCheck` resets pause/unpause but not
     init) — low priority, as their init registrations are library-internal;
   - objects that never fire their event and are never closed retain their registrations permanently; the
     registered closures capture user state, so dynamic creation patterns grow the registry unboundedly.
     Related, new: an actor **with no current behavior** now *buffers* incoming messages instead of failing
     the asks — an actor that will never get a behavior accumulates messages unboundedly too;
   - a `Closeability` compound whose sources were closed **individually** (directly or via another derived
     object) leaked its own close registrations: the per-source wiring ran the compound's `onClose`
     behaviors when the last source closed, but the reset lived only in `Closeability.closeAndCheck`,
     which that path never invokes. **RESOLVED:** the wiring now does `runOnClose(); resetOnClose()` when
     the last source closes, and `closeAndCheck` no longer resets synchronously — which also fixes a
     related bug where future-backed compounds (`Closeable.streamFromFuture`/`signalFromFuture`) lost
     their `onClose` behaviors entirely when closed via the derived object: the synchronous reset ran
     ahead of the wiring, which for future sources executes asynchronously on the future's execution
     context;
   - `PBeh.or`/`and` (and the extensions) register a fresh composite on every call — composing per message
     would register one new behavior per message. Worth a "compose once, at setup" note in the scaladoc.

4. **`IdGenerator` is thread-safe** — `java.util.Random` is CAS-based and `UUID.randomUUID` does not collide.
   Two test-only nits: `setSeed`'s check-then-act on a plain `var` can be raced, and once `lazy val random`
   has been forced by a `generate` call, a later `setSeed` has no effect. Neither matters in production.

---

## What is already good

- The temporary policy preserves the "users may share ids" rule exactly: `addId`-attached ids are never
  auto-unregistered; only freshly generated ids are.
- `reset-on-close` for pause/unpause/beat in `BaseActor` and the generators removes the largest known leak class.
- The composition API reports failures via `Option` and never silently overwrites a taken id (single-threaded).
- Ids embed a full UUID, so generated-id collisions are practically impossible — the concrete corruption paths
  are the concurrency races above, not the generator.

## Recommended order of work

1. ConcurrentHashMap + `putIfAbsent` in `Behaviors` (CRITICAL) — re-run the stress test, expecting 0 lost
   entries and 0 double-wins. **DONE (uncommitted):** the four registries are now `ConcurrentHashMap`s with
   lock-free reads and all writes (register/unregister/reset) under a single private lock, which keeps the
   cross-registry uniqueness check and the insert one atomic step. Stress re-run: 0 double-wins in 500
   same-id rounds, 0 of 160,000 registrations lost; full suite 672/672 green.
2. Same treatment (or a threading rule) for `BehaviorRegistry`'s HashSets. **DONE (uncommitted):** the three
   per-event sets (`behs`, `fails`, `temporary`) are now `ConcurrentHashMap.newKeySet`s. No lock is needed —
   unlike `Behaviors` there is no cross-registry uniqueness invariant; the concurrent sets alone close the
   corruption class, and iteration during `run()` is weakly consistent (an id added mid-run simply runs at the
   next firing). Stress-verified: 4 concurrent attach threads + 5,000 one-shot registrations against 2 threads
   firing the event 100 times each — no exceptions, all ids survived; full suite 672/672 green.
3. `NonFatal` + guarded fail handlers in `BehaviorRegistry.run` (MEDIUM 2). **DONE - see MEDIUM 2.**
4. Stop discarding registration results in the `registerF`-family (MEDIUM 1). **RESOLVED - no action
   needed** (see MEDIUM 1: generated ids cannot collide).
5. `resetOnInit` on close (LOW 3) — **DONE** (the close path resets init, pause, unpause, beat, and close).
   The "compose once" scaladoc note on `PBeh.or`/`and` — **still open** (LOW 3.3).
6. D6 type-safety hardening and id scoping (HIGH) — a design discussion, deliberately deferred until now.
   **DONE/CLOSED.** Reconsidered against the current code: the unchecked casts at retrieval are gone
   (both `getPBeh` and `getTBeh` verify stored `ClassTag`s - a wrong-typed retrieval is `None`), so
   `SetBehavior`/`Spawn`/lifecycle attachment with a wrong-typed id is rejected or reported and removed
   instead of executing. The message-carried id channel is gone (see HIGH 2), and the residual
   remote-`SetBehavior` surface is narrowed to switching among the actor's own type-compatible behaviors -
   an integrity nuisance only if a remote peer is untrusted, which the current trust model (in-process
   systems) does not assume. Remaining, by design: the `ClassTag` erasure limit (differently parameterized
   generic message/state types are indistinguishable) and the global id namespace within one JVM (D1:
   ids double as debugging handles). The remote-trust question - restricting which system messages a
   `RemoteSystem` may deliver - is recorded under HIGH 2 as a future feature decision, not open work.
