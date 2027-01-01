<!-- vibe-session: 854dfc5e-8e01-8b55-a936-5c0b7ac06295 -->
# Persistence v2 — implementation specification

**Status:** approved design; implementation in progress. Phase 9.2 is complete and independently reviewed; phase 9.1 remains open only for its explicit follow-up probes, and later phases remain unimplemented. This document records both the target behavior and completed-phase evidence. It is the **only source of truth for Persistence v2 implementation**. Earlier drafts, session task-specs, and interview notes are historical and are not alternative requirements.


## 1. Purpose and boundaries

Persistence v1 snapshots and recovers one actor at a time. Persistence v2 snapshots and recovers one local actor network: either an `ActorSystem` registry or an ordinary actor's descendant subtree within a system.

The confirmed boundaries are:

- **System required:** Every actor belongs to an `ActorSystem`. `Actor.system` is mandatory and `ActorSystem.system == this`. Multiple local ActorSystems may exist in one JVM.
- **Capture root:** The actor supplied to coordinated persistence, or receiving live `SystemMsg.Persist`, is the root. An ActorSystem captures its registered actors; an ordinary actor captures its descendant subtree. Capture never ascends to a higher root.
- **Recovery runtime:** Same JVM only, after the original actors are closed. Whole-system recovery follows shutdown. A closed subtree may recover into a running ActorSystem while unaffected actors continue.
- **Operations:** Each operation has one root and scope. There is no JVM-global operation lock; overlapping requests are resolved per actor.
- **Topology:** Local parent/child/system relationships only. Fresh-process recovery, peer or remote system recovery, and arbitrary actor references held in user state or behavior closures are out of scope.
- **Consistency:** Capture and recovery are best-effort and parallel where possible. Neither mode provides an atomic network-wide cut.

## 2. Public model and compatibility

### 2.1 `ActorData`

`ActorData.CurrentVersion` becomes **2**. `version` is a schema version, not a generation identifier. Version-1 data fails clearly with `ValidationException`; inline v1 adaptation is rejected and migration is external.

The field set is below. It contains no regular-message or system-message queues.

```scala
final case class ActorData(
  version: Int = ActorData.CurrentVersion,
  id: ActorId,
  msgTag: String,                 // Msg runtime-class key from TypeKey
  stateTag: String,               // State runtime-class key from TypeKey
  state: String,                  // serialized with Serializer[State]
  behaviorStack: List[PBehId],    // top-first
  onInit: Set[BehId | TBehId],
  onInitFailed: Set[FailId],
  onPause: Set[BehId | TBehId],
  onPauseFailed: Set[FailId],
  onUnpause: Set[BehId | TBehId],
  onUnpauseFailed: Set[FailId],
  onClose: Set[BehId | TBehId],
  onCloseFailed: Set[FailId],
  onBeat: Set[TBehId],
  onBeatFailed: Set[FailId],
  heartbeatId: HeartBeatId,
  children: Set[(ActorId, String)],             // child id and Msg class-tag
  parent: ActorId,                              // Empty means no parent
  system: ActorId,                              // mandatory; a system record names itself
  tags: Set[String],                            // effective registration tags
  useSerialDispatch: Boolean,
  persistOnClose: Boolean,
  isSystem: Boolean,
  actorRefs: Set[(ActorId, String)],             // registry member id and Msg class-tag
  systems: Set[ActorId]                         // peer ids; persisted but not recovered in v2 (postponed to v3)
)
```

Field and validation rules:

- `parent` may be empty. `system` must be nonempty and match the recovery target. An ActorSystem record has `isSystem = true` and `system == id`; an ordinary record has `isSystem = false`.
- `isSystem` is sufficient because `BaseActor` construction is package-private and ActorSystem is the only production subclass. LogActor remains a BaseActor alias with its own type metadata.
- `tags` is the effective registration-tag set: the ActorSystem registry entry's tags when an entry exists at capture, otherwise the actor's own tags. The same set is restored to the recovered actor and used by its recovery registration; ordinary actors receive it through exactly one linking `Register` ask. Capturing it requires internal ActorSystem registry access.
- `actorRefs` is the ActorSystem root's registry manifest: member id and Msg class-tag only, including the system's own self-entry, with no tags. Whole-system recovery uses it for membership and Msg-key validation, validates but skips the root self-entry during member fan-out, and populates live `actorRefs` later through acknowledged linking `Register` asks.
- `systems` contains peer ids only. Peer tags, live `RemoteSystem` instances, and peer connections are not restored (this functionality is postponed to v3).
- Original actors compute `msgTag` and `stateTag` through a shared `TypeKey` helper from `ClassTag` runtime class names. Original construction does not need a registry merely to compute these keys. Erased generic arguments and identical class names from different classloaders are accepted limitations; non-generic protocols remain recommended.

### 2.2 Runtime type recovery

An explicit, immutable, same-JVM `RecoveryRegistry` is passed contextually to recovery, recursive `SystemMsg.Recover`, and `Spawn`. It is live context and is never serialized.

Each `(msgTag, stateTag)` class-name pair resolves:

- `ClassTag[Msg]` and `ClassTag[State]`;
- `Serializer[State]`;
- typed construction and recovery logic, including any ActorSystem- or LogActor-specific construction;
- resolution of well-known and user-defined `ActorTag` instances.

Original construction still uses its normal `ClassTag` and `Serializer[State]` requirements. Registry construction logic captures the state serializer for recovery, so typed root calls need caller ClassTags for verification, not duplicate serializer arguments.

Missing or ambiguous type or tag metadata fails root recovery or closes/omits a non-root member. Unknown custom tags are not silently skipped. Individual missing behavior ids and unresolvable heartbeats retain the v1 warn/skip and default-fallback policies.

`Serializer[Msg]` is removed from actor and builder context bounds. `ClassTag[Msg]` and `ClassTag`/`Serializer[State]` remain. Root ClassTag checks have the same erasure limits as class-name keys.

### 2.3 Actor construction and linking

- `Actor.system` becomes nonoptional. `Actor.apply` and `ActorBuilder` require an explicit system; independent overloads and `withNoSystem` are removed. A missing system is a compile error, not a runtime throw.
- Every ordinary actor receives its final system at construction: the caller-supplied target for subtree recovery or
  the new root for whole-system members. ActorSystem implements `system == this` through a special construction path
  whose exact mechanics must be compile-probed.
- `parent` remains optional. V2 implements only minimal initial parent/child attach and rollback capability. `RegisterAsParent` is restricted to initial, approved recovery attachment. General runtime parent replacement,
  reparenting coordinators, cycle detection, and cross-system moves are not part of this feature.
- Public `ActorBuilder` remains immutable. Finding 10 is implemented through a shared package-private `ActorAssembly` used by the builder and a mutable internal recovery configurator. Recovery must not chain public builder copies or  duplicate behavior-attachment logic.
- Core remains dependency-free and uses Scala 3 braces syntax. New validation and asynchronous failures use `Try`, `Failure`, failed `CloseableFuture`s, or `InvalidState` responses rather than production throws.

### 2.4 Backend and entry points

The singleton `Persistence.set` backend remains. `Persist.recover(actorId)` is replaced by the new contract `recover(systemId, actorId)`. `persist(data)` keys records by `(data.system, data.id)`.

Backend and caller requirements:

- Records from different local systems must not collide when their actor ids are equal.
- The backend must support parallel calls. Storage layout is the user's choice; separate files or other separate storage entities are recommended for parallel writes.
- The backend guarantees that records belong to one generation. The library adds no generation field. `ActorData.version` does not provide generation identity.
- Callers serialize `Persistence.set` backend/generation changes and recover only after persistence completes and the original actors close. Partial or orphan record cleanup belongs to the user/backend.
- It is forbidden to duplicate an actor by recovering it before the original one is closed.
- Low-level `Persistence.persist(actor)` remains a synchronous per-actor `Try[Unit]` primitive. Network persistence coordinates parallel calls to it. There is no total persistence or recovery report.

Conceptual typed recovery entry points are:

```scala
def recover[Msg: ClassTag, State: ClassTag](
  rootId: ActorId,
  targetSystem: ActorSystem[?]
)(using RecoveryRegistry, ExecutionContext): CloseableFuture[BaseActor[Msg, State]]

def recoverSystem[Msg: ClassTag](
  systemId: ActorId
)(using RecoveryRegistry, ExecutionContext): CloseableFuture[ActorSystem[Msg]]
```

`recover` starts direct closed-subtree recovery into the caller-supplied running target system and rejects root data with `isSystem = true`, directing the caller to `recoverSystem`. `recoverSystem` starts whole-system recovery, reads the root at `(systemId, systemId)`, and rejects a non-system root. Automatic casting between these typed root APIs is forbidden.

`SystemMsg.Recover` is used only after the direct root call, for descendants and link restoration. Whole-system recovery reads membership from the root `ActorData.actorRefs` manifest and uses `Recover(memberId, recursive = false)` for each non-root member; the root self-entry is not fanned out. Subtree recursion uses `Recover(childId, recursive = true)` through the recovered root or parent and each record's `children`, not an already-populated live recovered `actorRefs`.

## 3. Persistence semantics

### 3.1 Trigger modes

**Coordinated shutdown persistence** is opt-in through a `persistOnClose` root or an explicit coordinator, not automatic on every close. Member closes are covered by the same coordinated operation rather than starting independent network snapshots. Duplicate requests still follow the per-actor suppression rules below.

**Live `SystemMsg.Persist`** does not close or drain actors. The receiver roots the same registry or subtree scope and broadcasts the request. Capture is immediate and best-effort using public `pause()` → field copy → `unpause()`. The message loss is accepted and the `ask` returns`Done` silently despite it. Recovery occurs only later, after the originals close.

No regular or system messages are persisted in either mode. `ActorData.messages` is removed and `sysMsgs` remains excluded. Finding 9 from Persistence-Vulnerabilities.md is moot and dropped. SystemMsg/LogMsg serializers are postponed to v3.

### 3.2 Coordinated shutdown sequence

1. **Drain while running.** Actors accept and process all new regular sends while existing regular and system queues drain toward empty/no in-flight processing or a shared bounded timeout. Sustained senders can postpone completion. Existing system messages drain; essential system/control messages remain accepted.
2. **Pause at the cutoff.** Pause each actor and reject new regular sends. There is no sender tagging and no internal-versus-external drain-send distinction. Cutoffs are per actor and best-effort, not an atomic network cut.
3. **Already paused.** An actor already paused at shutdown start stays paused. It receives no special drain and no temporary unpause. Regular leftovers fail at the cutoff, then the operation continues.
4. **Pause failure.** Log pause/onPause failure and enter a separate capturing state that rejects new regular sends and stops new regular polling. Capture proceeds best-effort; an already in-flight behavior may finish during copy.
5. **Root `onClose`.** After the shared cutoff, run root `onClose` first. Root `onClose` failure skips root capture and teardown; members continue best-effort and the root operation fails after all operations settle.
6. **Member `onClose`.** Run member `onClose` callbacks in parallel. A non-root failure aborts only that member's capture and teardown. Messages emitted by any `onClose` are not drained and may fail or be omitted. Rollback cannot undo processed messages, failed leftovers, or user callback side effects.
7. **Capture.** Run all eligible captures in parallel under the pause/capturing state. Store actor fields only, never queues. Persistence failure is logged and does not prevent shutdown or fail close by itself.
8. **Teardown and completion.** Run all eligible teardown operations in parallel, mark actors closed, and perform current cleanup. The root coordinator uses all-settled accumulation and completes only after every member operation settles. Persistence requests after close are ignored.

Topology changes during drain are best-effort and may produce omitted or failed members. Persistence failure is log-only under the no-total-report model; callers must inspect logs and the backend before attempting recovery.

### 3.3 Live Persist completion and failures

A live Persist root ask waits for all member operations to settle:

- Root capture or write failure fails the ask after settlement.
- Non-root failures are logged and the ask returns `Done` after settlement.
- A suppressed duplicate completes successfully immediately instead of waiting.

Root failure tells the caller not to use that operation. Partial or orphan records remain the user/backend's responsibility.

### 3.4 Duplicate suppression

Duplicate requests are handled per actor. Active-operation state and clean/dirty state are separate and synchronized; a single `isPersisted` Boolean cannot represent both safely.

- Starting an operation marks the actor active before capture/write begins. While it is active, any new persistence request is ignored and treated as successful immediately, including coordinated shutdown persistence arriving during an active live `SystemMsg.Persist`. The duplicate does not wait for the active write or mirror its later outcome. Overlapping roots apply this suppression independently per actor.
- Any state-affecting event marks the actor dirty: regular or system messages, beat/lifecycle callbacks, behavior or state changes, and topology/registration changes. Only a provably untouched actor may reuse an earlier snapshot.
- Successful completion marks the actor clean only if no state-affecting event occurred since capture began; completion must not erase dirt produced during the write. Failure clears the active state but leaves the actor dirty, permitting a retry. A later request after a dirty event starts a new operation, while a request during an active operation or after a provably clean capture is ignored as successful. Requests after close are ignored.
- The active and dirty transitions must be synchronized so an event concurrent with completion cannot be lost. The intentional cross-mode consequence is that coordinated shutdown may close with only the earlier live snapshot when its request is suppressed by an active live Persist.

## 4. Recovery semantics

### 4.1 Results and coordination

Recovery returns typed roots: `CloseableFuture[BaseActor[Msg, State]]` for an ordinary root and `CloseableFuture[ActorSystem[Msg]]` for a system. There is no total recovery report or structured partial-report  channel.

Synchronous backend calls run on the recovery ExecutionContext. Coordination uses custom all-settled accumulation, not the fail-fast/close-others default `CloseableFuture.sequence`. Root failure fails with a recovery or validation exception. Non-root failure is logged and omitted.

Every registration, recovery, and linking step that needs confirmation uses `ask` and awaits its operation-specific reply. Use `Ref` when a reference is produced and `Done` when only completion is confirmed; do not assume a universal `Done`. Fire-and-forget tells can be reordered and are not proof of registration, linking, or recovery.

### 4.2 Recovery sequence

1. **Load and validate the root.** Read `(systemId, rootId)` from the configured backend. Validate schema version, id, system, `BaseActor` vs `ActorSystem`, and root ClassTags against the RecoveryRegistry.
2. **Build and initialize the root with a hold.** Use registry construction logic and the internal configurator with the final system and `recoveryHold = true`, then run full `initialize()`/`onInit` before ordinary registration or parent/child linking.
   - Recovery suppresses only the internal onInit auto-registration for ordinary actors; normal non-recovery actors keep their current behavior. No `Register` is sent from recovery-time ordinary `onInit`.
   - ActorSystem self-registration remains a synchronous special path.
   - User `onInit` sees the final system but possibly no parent; recovered ordinary actors are not yet discoverable through new live `actorRefs` entries. Pre-existing target-system entries remain visible. Regular messages and `onBeat` are held. All supported system messages may process. An independent Pause remains effective after the hold is cleared.
3. **Register and validate the root before descendants.** For an ordinary root, send its single tracked `Register(ref, effectiveTags)` ask during linking and await `Ref`; validate the target system id and effective tags, then attach its persisted parent when nonempty and the corresponding parent/child link through minimal initial-link capability. For an ActorSystem root, validate synchronous self-registration/self-link and effective tags, then read its `actorRefs` manifest. Initial root registration or link failure closes/unregisters the root and fails before descendants. Early `onInit` and external side effects are not transactional.
4. **Recover members after root success.**
   - **Whole system:** use the root `ActorData.actorRefs` manifest, skip `rootId`, and recover each non-root member in parallel with the root as its final system. Build and initialize each member with recovery-time auto-registration suppressed; do not send `Register` from `onInit`. Validate each manifest Msg key against the member's `ActorData.msgTag`. The member's `ActorData.tags` is the sole restored-tag source; the root manifest has no tags. The live `actorRefs` map is populated only by acknowledged linking registrations; id-only placeholders are forbidden.
   - **Subtree:** send `SystemMsg.Recover(childId, recursive = true)` asks through recovered roots/parents. Each child is built and initialized with auto-registration suppressed, then undergoes the initial linking and registration of step 5 before its own descendants are attempted. Siblings may proceed in parallel. Await registration and operation-specific replies.
   - A non-root tag-resolution, Msg-key validation, recovery, registration, or initial-link failure closes/omits that recovered subtree and is logged. Unrelated members and overall root recovery may continue successfully.
5. **Link and register members exactly once.** During linking, minimal initial-link messages restore parent/child links and every recovered non-root ordinary member sends exactly one tracked `Register(ref, effectiveTags)` ask to the final ActorSystem; each ask is awaited for `Ref`. The ordinary root was registered in step 3 and the ActorSystem root uses synchronous self-registration. No member receives a second ordinary `Register`. For subtree members, both registration and initial linking complete before their own descendants as required by step 4. Record expected parent/child/system links and effective tags from each member's `ActorData` in the shared live recovery context. All supported system messages may interleave during the hold, including Pause, Persist, behavior changes, Close, and currently supported topology messages. General runtime parent replacement is outside this feature.
6. **Barrier and validate.** Wait for all recovery, registration, and linking operations to settle, including every
   `Register` ask. Validate expected parent/child/system/actorRefs links and lifecycle state against the snapshot.
   Validate live registration tags against each recovered member's `ActorData.tags` and Msg keys against the
   `children`/`actorRefs` manifests; the root `actorRefs` manifest supplies no tags.
   - A root mismatch or close found now fails the whole future and closes/unregisters **all newly recovered actors**,
     including healthy non-roots. This is the explicit late-interference exception to initial root-first cleanup.
     Pre-existing target systems and parents are not closed.
   - A non-root mismatch closes/omits the affected member and recovered dependents whose links become invalid. Unrelated
     healthy members continue and overall recovery may succeed. Other allowed control changes to non-topology state
     remain latest-control-wins.
7. **Activate root-first after the barrier.** Clear `recoveryHold` root-first/breadth-first through actor control
   messages. Regular processing and `onBeat` then follow the actor's independent paused state; activation does not
   override an independent Pause. A late non-root activation failure is closed/omitted and logged. A late root failure
   fails and closes all remaining recovered actors. Complete the root future only after activation attempts finish.
   Success returns the typed root even with non-root omissions; failure carries an exception, not a total report.

### 4.3 Failure summary

| Operation | Root failure | Non-root failure |
|---|---|---|
| Live Persist | Fail the ask after all members settle | Log; return `Done` after settlement |
| Coordinated shutdown | Root `onClose` failure skips root capture/teardown and fails the operation after settlement | Abort only that member's capture/teardown; log and continue others |
| Initial recovery | Close/unregister root and fail before descendants | Close/omit the affected recovered subtree; log; overall recovery may succeed |
| Final validation or activation | Fail and close/unregister all newly recovered actors | Close/omit affected members and invalid dependents; log; overall recovery may succeed |

For coordinated shutdown, persistence failure alone is log-only and does not fail close. For every operation, cleanup
of newly recovered actors must not close pre-existing target systems or parents.

## 5. `Spawn(ActorData)`

Replace current same-type Spawn with the conceptual shape
`Spawn(data, executionContext = None)(using RecoveryRegistry)` for ordinary parents only. ActorSystem continues to
refuse Spawn. Exact Scala syntax must be compile-probed.

Normative behavior:

- Data supplies id, state, behavior/lifecycle ids, heartbeat, effective tags, dispatch, and `persistOnClose` through the
  shared `ActorAssembly`.
- The receiver supplies parent and final system and adds the Child tag. The child initializes after attachment and the
  ask answers `Ref`.
- Validate version, type, state, and tags. Require `isSystem = false`, empty children/actorRefs/systems collections,
  `data.system == receiver.system.id`, and `data.parent` empty or equal to the receiver id.
- Empty `data.id` generates a fresh id. A duplicate id fails with `InvalidId`.
- `executionContext` remains an optional **live, non-persisted** Spawn override for normal creation. If absent, use the
  operation/receiver caller ExecutionContext. Recovery never restores an original ExecutionContext and always uses the
  recovery caller ExecutionContext for non-serial actors.

## 6. Retained mechanics and accepted limitations

Existing mechanics that remain normative unless explicitly changed above:

- `Serializer[T]` remains String-based. `Serializer[State]` and the common default serializers remain; core adds no
  dependency.
- Behavior stacks are persisted top-first and rebuilt bottom-first. Individual missing behavior ids are logged and
  skipped. Unresolvable heartbeats use the default fallback with a warning. Instance-owned temporary handlers are
  recreated by construction logic rather than recovered as closures of the original actor.
- Existing registration and Spawn asks return `Ref` where a reference is produced; completion-only operations return
  `Done`. Fire-and-forget `tell` has no acknowledgement.
- `persistOnClose` and `useSerialDispatch` are restored. Non-serial recovered actors use the recovery caller's
  ExecutionContext; original custom parallel ExecutionContexts are not restored.

Accepted limitations:

- Live snapshots can omit queued or in-flight work silently. Coordinated snapshots have per-actor cutoffs, not an
  atomic network cut, and topology changes during drain are best-effort.
- Early recovery `onInit` runs before ordinary member registration/linking, so recovered members are not yet
  discoverable through new live `actorRefs` entries. Early `onInit` and allowed system messages can cause external side
  effects before final validation; cleanup cannot undo messages or user code that already ran.
- Effective and own tags are intentionally collapsed; own tags are only the fallback when no registry entry exists at
  capture.
- Persistence failure is log-only. Callers must inspect logs and the backend before recovery.
- Final topology validation cannot prove that user/backend records came from one generation.
- ClassTag class-name keys do not distinguish erased generic arguments or identical names from different classloaders.
- Paused state, pending asks/promises, and queues are not persisted. Recovered actors start with empty queues and are
  unpaused unless independent control messages pause them during recovery.
- Immediate duplicate success lets a caller proceed before an active write finishes and hides its later outcome from
  that duplicate request.

## 7. Out of scope

The following are excluded from this feature:

- Fresh-process recovery and peer/remote system communication or `systems` restoration.
- Arbitrary user-held actor refs in state or behavior closures.
- Network transport and SystemMsg/LogMsg serializers.
- Regular/system message persistence and replay, and finding 9.
- Inline v1 adaptation and original custom parallel ExecutionContext restoration.
- Total persistence/recovery reports and structured partial-report channels.
- Global live actor or ActorSystem registries and guaranteed generation garbage collection.
- General runtime reparenting, parent replacement outside initial recovery linking, reparenting coordinators, and
  cross-system moves.

## 8. Verification and acceptance criteria

Implementation is complete only when the following are demonstrated:

- **Schema and registry:** class-name keys, missing/ambiguous types and tags, v1 rejection, system-plus-actor key
  separation, invalid kind/parent/system fields, typed-root ClassTag mismatch, effective-tag capture with own-tag
  fallback, manifest Msg-key validation without manifest tags, and generic-erasure limitations.
- **Construction:** explicit-system compile failures, ActorSystem self-link probe, heterogeneous Msg/State and custom
  tags, serial versus caller ExecutionContext, `persistOnClose` restoration, and ActorAssembly behavior equivalence.
- **Recovery integration:** whole-system and running-system subtree recovery; initial root failure before descendants;
  parallel non-root close/omit with overall success; early `onInit` order, parent visibility, and pre-link registry
  invisibility; exactly one acknowledged linking `Register` per recovered ordinary actor, no recovery-time ordinary
  `onInit` Register, and synchronous ActorSystem self-registration only; effective-tag restoration from member
  `ActorData.tags`, including tags differing from own tags and across members; root self-entry exclusion from fan-out;
  manifest Msg-key mismatch and root versus non-root tag/registration failure handling; regular/`onBeat` hold;
  independent Pause; final root versus non-root mismatch cleanup; late root close-all; root-first activation; and proof
  that cleanup does not close pre-existing target actors.
- **Persistence concurrency:** sends accepted during simplified drain, timeout leftovers, pause-cutoff rejection,
  already-paused handling, pause-failure best effort, phased root/member `onClose` order, parallel capture/teardown,
  all-settled completion, onClose rollback limits, root versus non-root live ask outcomes, active/clean duplicate
  timing including cross-mode overlap, and dirty events from callbacks or topology changes.
- **Spawn:** heterogeneous registry construction, every template validation, id generation and duplicates, optional
  ExecutionContext, initialization after attachment, `Ref` response, and ActorSystem refusal.
- **Initial linking only:** initial attach and rollback required by recovery. General reparenting cycle and concurrency
  tests belong to a separate feature and are not acceptance criteria for this one.

Run and report:

1. `tools/probe` for ActorSystem self-link and all conceptual public signatures.
2. `tools/check --clean` with **0 errors and 0 warnings**.
3. Focused actors suites, then `tools/testsuite --all` because actor, system, and lifecycle changes are cross-cutting.
4. `tools/doc-refs` and `tools/spec-graph validate`.
5. `tools/ab` for critical regressions where practical.

No tests or successful compile probes were run when this specification was approved.

## 9. Implementation to-do list

Work in dependency order; cross-references identify pieces reused by later phases. Each phase includes migrating its affected production call sites, test fixtures, and tests, plus focused verification, and section 8 remains the final acceptance gate. Check a box only when its implementation and verification evidence exist. Exact syntax marked for probing must be settled with `tools/probe` before production code relies on it.

### 9.1 Probe and freeze the construction and API seams

- [ ] Probe the special ActorSystem construction path, proving `ActorSystem.system == this`, synchronous self-registration/self-link, and package-private `BaseActor` construction with ActorSystem as the only production subclass.
- [x] Probe the conceptual typed signatures of `recover`, `recoverSystem`, and `Spawn(ActorData)`, including `RecoveryRegistry`, `ExecutionContext`, `ClassTag`, and `CloseableFuture` requirements. Change syntax only where required; do not change the approved semantics. **Result:** the proposed syntax compiles with a stub registry; implementations remain absent.
- [ ] Probe the shared `ActorAssembly`, mutable internal recovery configurator, `recoveryHold` control message, minimal initial parent/child attach and rollback messages, and operation-specific `Ref`/`Done` replies.
- [ ] Confirm that mandatory-system call sites fail at compile time rather than through a runtime throw, and that the core remains dependency-free with Scala 3 braces syntax.
- [x] Record the probed signatures and mechanics in this document before using them as implementation contracts.

**Probe results — phase remains open.** The snippets were compiled inside the library with `tools/probe` and removed afterwards. Positive stub probes emitted only unused-parameter warnings. At the end of phase 9.1, no production Scala code had changed and no generated Scala files remained under `src/main/scala`; only this document had changed. The probe inputs remain in gitignored `.thinkrail/context` for reproduction.

**Follow-up:** Return to the three open probes after implementing the relevant logic: ActorSystem self-link, ActorAssembly, and mandatory-system call sites after phase 9.4; `recoveryHold` and initial parent/child attach/rollback after phases 9.10–9.14. Close 9.1 only when those in-source compile/runtime probes pass; stub and self-type probes alone are not sufficient evidence.

- **Current ActorSystem:** `parent` and `system` default to `None` (`BaseActor.scala:40`, `BaseActor.scala:41`). A runtime smoke confirmed that the direct `systems`/`actorRefs` writes make self-registration by id and System tag visible immediately after factory initialization, local, and without a self-child link (`ActorSystem.scala:318`, `ActorSystem.scala:319`, `ActorSystem.scala:351`).
- **Self-link candidate:** self-type probes compiled both `override val system: Option[ActorSystem[?]] = Some(this)` and the corresponding `override def`. The `def` form is the candidate because it adds no initialization-order state. Mixing it into the real ActorSystem and proving `sys.system == Some(sys)` at runtime remain unverified. Direct construction fails even inside the package because the ActorSystem constructor is strictly `private` (`ActorSystem.scala:19`).
- **Visibility:** in-package `BaseActor` construction and the `LogActor` alias compile; construction outside `actors` fails because the constructor is `private[actors]` (`BaseActor.scala:35`). The main-tree scan found ActorSystem as the only production subclass; test sources also contain subclasses that later migration must cover.
- **API syntax:** the proposed `recover`/`recoverSystem` signatures, an enum `Spawn(data, executionContext = None)(using RecoveryRegistry)`, and package-private assembly/configurator traits compile with a stub `RecoveryRegistry`. Current construction without `Serializer[Msg]` fails, and current typed recovery returns `Try` rather than `CloseableFuture` (`Persistence.scala:201`). Enum default arguments and pattern matching still need verification in the real `SystemMsg` (`SystemMsg.scala:72`).
- **Missing mechanics at the 9.1 probe:** `Recover`, `RegisterAsParent`, `RecoveryHold`, and `Persist` were not current `SystemMsg` members. `RecoveryRegistry`, `TypeKey`, `ActorAssembly`, `recoveryHold`, and `recoverSystem` were absent. Phase 9.2 has since introduced `TypeKey`; the other mechanics remain later-phase work. Assigning `parent` fails because it is a val; `ActorBuilder.buildActor` and `ActorSystem.actorRefs` are private (`ActorSystem.scala:33`). Current Register/Spawn asks compile with `CloseableFuture[SystemMsg]` and `Ref` replies, completion-only operations use `Done`, and `CloseableFuture.sequence` remains fail-fast with close-others behavior (`CloseableFuture.scala:578`).
- **Mandatory system and build:** current independent `Actor.apply` and `withNoSystem` compile. A replica builder with a mandatory system fails at the call site solely for the missing argument; the real call-site migration remains phase 9.4. `build.sbt` confirms Scala 3.9.0, `-no-indent`, and root dependencies only in Test.

### 9.2 Implement the `ActorData` v2 schema and validation

- [x] **Schema:** Set `ActorData.CurrentVersion` to 2 and implement the field set in section 2.1, including mandatory `system`, optional `parent`, effective `tags`, `useSerialDispatch`, `persistOnClose`, `isSystem`, and peer `systems` ids.
- [x] **Queues:** Remove `ActorData.messages`, keep `sysMsgs` excluded, and persist no regular-message or system-message queues.
- [x] **Behavior metadata:** Persist `behaviorStack` top-first, all lifecycle/failure id sets, `onBeat` ids, and `heartbeatId` using the existing id types.
- [x] **Topology manifests:** Store `children` and `actorRefs` as `(ActorId, Msg class-tag)` pairs. Keep tags out of `actorRefs`; include the ActorSystem self-entry when capturing its registry manifest.
- [x] **Validation:** Reject unsupported versions, empty or mismatched `system`, invalid kind/parent/system combinations, and malformed manifests. An ActorSystem record has `isSystem = true` and `system == id`; an ordinary record has `isSystem = false`.
- [x] **Compatibility:** Fail version-1 data clearly with `ValidationException`; do not add inline v1 adaptation or a generation field. Migration remains external.
- [x] **Tests:** Cover full and empty-collection capture/restoration round trips for every field, invalid version/kind/parent/system data, top-first behavior stacks, manifest shape, and the absence of queues and manifest tags.

**Phase 9.2 evidence — complete.** Capture assembles subclass-specific manifests and then validates the final `ActorData` through the shared `validateRecord` before unpausing; recovery applies that same record validation plus the caller's `ClassTag` checks. This prevents the backend from accepting a capture that recovery would reject. Every recovery test with an original actor closes it and waits for deregistration before recovery.

**Pulled-forward prerequisites and interim boundaries:** the shared `TypeKey`, the recovery `targetSystem` argument, effective-tag registry access, and ActorSystem manifest capture were pulled forward as phase-9.2 prerequisites; their owning later phases remain open. `RecoveryRegistry`, backend rekeying, mandatory-system construction, parent/child linking, `recoverSystem`, and the final recovery APIs remain later-phase work. Unknown-tag warn/skip and `Serializer[Msg]` bounds remain until phase 9.3. Ordinary systemless capture fails with `ValidationException` until phase 9.4 removes independent construction.

**Verification:**

- `tools/check --clean` — **0 errors, 0 warnings**, also rerun by the independent reviewer.
- `tools/testsuite '*PersistenceSpec'` — **62/62 passed**, also rerun by the independent reviewer.
- `tools/testsuite --all` — **812/812 passed**. The independent re-review also ran all actors suites: **331/331 passed**.
- `tools/doc-refs` — **39 references OK**. Session-tag and `git diff --check` passed; spec-graph validation reported only the two known dangling parent links.
- Independent review was performed by a generic main-model child (`mistral-5-0-flash`), explicitly authorized because the named reviewer's session-cached model was unavailable. The first review requested changes for capture/validate asymmetry and eight recover-before-close tests. Both findings were fixed and widened re-review returned **approve** with no findings.

### 9.3 Add `TypeKey` and `RecoveryRegistry`

- [ ] **Type keys:** Implement the shared `TypeKey` helper from `ClassTag` runtime class names for `msgTag` and `stateTag`; original construction must not need a registry merely to compute these keys.
- [ ] **Registry context:** Add an explicit, immutable, same-JVM `RecoveryRegistry` passed contextually to recovery, recursive `SystemMsg.Recover`, and `Spawn`; never serialize it.
- [ ] **Resolution:** Resolve each `(msgTag, stateTag)` pair to `ClassTag[Msg]`, `ClassTag[State]`, `Serializer[State]`, typed construction/recovery logic, and well-known or user-defined `ActorTag` instances.
- [ ] **Special construction:** Include ActorSystem- and LogActor-specific construction and type metadata in registry resolution.
- [ ] **Serializers:** Capture the state serializer in registry construction logic so typed root calls verify caller ClassTags without duplicate serializer arguments. Remove `Serializer[Msg]` actor/builder bounds while retaining the required Msg/State ClassTags and State serializer.
- [ ] **Failure behavior:** Fail root recovery for missing or ambiguous root metadata; close/omit affected non-root members for member metadata failures. Never silently skip unknown custom tags.
- [ ] **Retained fallbacks:** Keep individual missing behavior ids on the v1 warn/skip path and unresolvable heartbeats on the default-fallback-with-warning path.
- [ ] **Tests:** Cover heterogeneous Msg/State pairs, custom tags, special actor construction, missing and ambiguous types/tags, root ClassTag mismatch, and the documented generic-erasure and classloader-collision limitations.

### 9.4 Make the system mandatory and share `ActorAssembly`

- [ ] **Mandatory system:** Make `Actor.system` nonoptional; require an explicit system in `Actor.apply` and `ActorBuilder`; remove independent overloads and `withNoSystem`.
- [ ] **Final-system injection:** Construct every ordinary actor with its final system: the caller-supplied target for subtree recovery or the new root for whole-system members. Keep `parent` optional until initial linking.
- [ ] **ActorSystem path:** Use the probed special construction path for `system == this` and preserve LogActor as a BaseActor alias with its own metadata.
- [ ] **Shared assembly:** Extract a package-private `ActorAssembly` used by both the immutable public `ActorBuilder` and the mutable internal recovery configurator. Do not chain public builder copies or duplicate behavior-attachment logic.
- [ ] **State restoration:** Wire assembly restoration of state, bottom-first behavior stacks, lifecycle ids, instance-owned temporary handlers, heartbeat fallback, effective tags, dispatch mode, and `persistOnClose`. Recreate temporary handlers through construction logic rather than recovered closures.
- [ ] **Execution contexts:** Use the recovery caller's ExecutionContext for non-serial recovered actors; do not restore original custom parallel ExecutionContexts.
- [ ] **Tests:** Cover explicit-system compile failures, ActorSystem self-link, heterogeneous Msg/State and custom tags, builder/recovery assembly equivalence, serial versus caller ExecutionContext, temporary-handler recreation, and `persistOnClose` restoration.

### 9.5 Migrate the backend contract

- [ ] **Singleton:** Keep the singleton `Persistence.set` backend.
- [ ] **Keying:** Replace `Persist.recover(actorId)` with `recover(systemId, actorId)` and key `persist(data)` records by `(data.system, data.id)` so equal actor ids in different local systems cannot collide.
- [ ] **Parallelism:** Require backend support for parallel calls; leave storage layout to the user/backend.
- [ ] **Generation contract:** Add no library generation field, selector, or guaranteed garbage collection. Callers serialize backend/generation changes, select one generation, recover only after persistence completes and originals close, and own partial/orphan cleanup.
- [ ] **Low-level primitive:** Keep `Persistence.persist(actor)` as a synchronous per-actor `Try[Unit]`; network persistence coordinates parallel calls to it.
- [ ] **Reports:** Do not introduce total persistence or recovery reports or structured partial-report channels.
- [ ] **Tests:** Cover system-plus-actor key separation, equal ids in multiple local systems, parallel backend calls, external generation isolation, and preservation of the synchronous low-level primitive.

### 9.6 Implement capture manifests and effective-tag handling

- [ ] **Effective tags:** Add internal ActorSystem registry capture access. For each actor, copy the registry entry's tags into `ActorData.tags` when an entry exists; otherwise fall back to the actor's own tags.
- [ ] **Registry manifest:** Capture ActorSystem `actorRefs` from the live registry, including its own self-entry, as member id and Msg class-tag only. Never place registry tags in this manifest.
- [ ] **Other topology:** Capture `children` as child id/Msg class-tag pairs and `systems` as peer ids only. Do not capture peer tags, live `RemoteSystem` instances, or peer connections.
- [ ] **Restoration source:** Restore the effective tag set to the recovered actor and use that same set for recovery registration. Do not add a separate `registrationTags` field.
- [ ] **Registration switch:** Add the recovery-specific internal suppression of ordinary `onInit` auto-registration while leaving normal non-recovery fire-and-forget registration unchanged. Keep ActorSystem self-registration synchronous.
- [ ] **Tests:** Cover registry tags differing from own tags and across members, own-tag fallback when no registry entry exists, root self-entry capture exactly once, tag-free manifests, peer-id-only capture, and unchanged normal auto-registration.

### 9.7 Implement per-actor duplicate suppression and dirty tracking

- [ ] **State:** Replace single-Boolean `isPersisted` logic with separate, synchronized per-actor active-operation and clean/dirty state.
- [ ] **Coordination scope:** Resolve overlapping requests per actor; do not introduce a JVM-global operation lock.
- [ ] **Active operation:** Mark the actor active before capture/write begins.
- [ ] **Dirty events:** Mark dirty on regular or system messages, beat/lifecycle callbacks, behavior or state changes, and topology/registration changes.
- [ ] **Active duplicates:** Ignore every request arriving while active and treat it as successful immediately, without waiting for the active write or mirroring its outcome. Apply suppression independently per actor for overlapping roots.
- [ ] **Cross-mode overlap:** Preserve the intentional rule that coordinated shutdown persistence arriving during an active live `SystemMsg.Persist` is suppressed, so shutdown may close with only the earlier live snapshot.
- [ ] **Completion:** Mark clean after success only if no state-affecting event occurred since capture began. Synchronize completion with dirty marking so concurrent events cannot be lost or erased.
- [ ] **Failure and later requests:** On failure, clear active state but leave the actor dirty for retry. Start a new operation after a dirty event, suppress a provably clean duplicate as successful, and ignore requests after close.
- [ ] **Tests:** Cover active/clean/dirty timing, failure retry, events during capture and completion races, cross-mode overlap, overlapping roots, callback and topology dirt, immediate duplicate outcomes, and post-close requests.

### 9.8 Implement live `SystemMsg.Persist`

- [ ] **Scope:** Root the operation at the receiver and broadcast the same registry or descendant-subtree scope; never ascend to a higher root.
- [ ] **No shutdown or drain:** Do not close or drain actors for live persistence.
- [ ] **Capture:** Perform immediate best-effort public `pause()` → field copy → `unpause()`, including user callbacks, and store actor fields only.
- [ ] **Message loss:** Accept silent omission of queued or in-flight work. Return `Done` despite that loss and permit recovery only later, after the originals close.
- [ ] **Completion:** Use all-settled coordination. Fail the root ask after settlement on root capture/write failure; log non-root failures and return `Done` after settlement.
- [ ] **Duplicates and cleanup:** Complete suppressed duplicates successfully immediately under phase 9.7. Leave partial/orphan cleanup to the user/backend and add no total report.
- [ ] **Tests:** Cover registry and subtree scopes, no close/drain, pause/callback order, queued and in-flight omission, root versus non-root outcomes, all-settled waiting, duplicate suppression, and post-close recovery restrictions.

### 9.9 Implement coordinated shutdown persistence

- [ ] **Trigger and scope:** Start only through a `persistOnClose` root or explicit coordinator, not automatically on every close. Root the operation at an ActorSystem registry or an ordinary actor's descendant subtree, and make member closes join the same coordinated operation rather than starting independent snapshots.
- [ ] **Drain while running:** Accept and process all new regular sends while existing regular and system queues drain toward empty/no in-flight processing or a shared bounded timeout. Keep essential system/control messages accepted; sustained senders may postpone completion.
- [ ] **Cutoff:** Pause each actor and reject new regular sends. Add no sender tagging or internal-versus-external drain-send distinction; keep cutoffs per actor, best-effort, and non-atomic.
- [ ] **Already paused:** Leave an already-paused actor paused, with no special drain or temporary unpause. Fail regular leftovers at the cutoff and continue.
- [ ] **Pause failure:** Log pause/`onPause` failure and enter a separate capturing state that rejects new regular sends and stops new regular polling. Continue capture best-effort while allowing an already in-flight behavior to finish during copying.
- [ ] **Root `onClose`:** After the shared cutoff, run root `onClose` first. On failure, skip root capture/teardown, continue members best-effort, and fail the root operation only after all operations settle.
- [ ] **Member `onClose`:** Run member callbacks in parallel. Abort only the affected member's capture/teardown on non-root failure. Do not drain messages emitted by any `onClose`; they may fail or be omitted, and rollback cannot undo processed messages, failed leftovers, or callback side effects.
- [ ] **Capture:** Run all eligible captures in parallel under the pause/capturing state and store fields only. Log persistence failure without preventing shutdown or failing close by itself.
- [ ] **Teardown and completion:** Run eligible teardown operations in parallel, mark actors closed, and perform current cleanup. Use all-settled root coordination and complete only after every member operation settles; ignore persistence requests after close.
- [ ] **Topology changes:** Treat topology changes during drain as best-effort and permit omitted or failed members. Direct callers to logs and the backend before attempting recovery.
- [ ] **Tests:** Cover sends accepted during drain, sustained-send timeout and leftovers, cutoff rejection, already-paused handling, pause-failure best effort, phased root/member `onClose` order and failures, `onClose` emissions and rollback limits, parallel capture/teardown, all-settled completion, log-only write failure, topology changes, duplicates, and post-close requests.

### 9.10 Add the recovery API, coordination context, and hold

- [ ] **Typed entry points:** Implement the probed `recover(rootId, targetSystem)` and `recoverSystem(systemId)` signatures and return types. Direct closed-subtree recovery into the running target; read whole-system root data at `(systemId, systemId)`.
- [ ] **Root-kind checks:** Reject `isSystem = true` data in ordinary `recover` with direction to `recoverSystem`, and reject non-system roots in `recoverSystem`. Do not redirect between them or automatically cast results.
- [ ] **Recursive messages:** Use `SystemMsg.Recover` only after the direct root call for descendants and link restoration.
- [ ] **Execution and accumulation:** Run synchronous backend calls on the recovery ExecutionContext and implement custom all-settled accumulation rather than fail-fast/close-others `CloseableFuture.sequence`.
- [ ] **Live recovery context:** Track recovered members, expected parent/child/system/`actorRefs` links and effective tags, and pending operation results in shared live context. Add no total or structured partial report.
- [ ] **Acknowledgements:** Use `ask` and await operation-specific `Ref` or `Done` replies for every registration, recovery, and linking step needing confirmation. Never treat fire-and-forget `tell` as proof.
- [ ] **Recovery hold:** Hold regular messages and `onBeat` while allowing supported system messages, including Pause/Unpause, Persist, behavior changes, Close, and currently supported topology messages. Preserve an independent Pause after the hold clears.
- [ ] **Tests:** Cover typed signatures, root-kind and ClassTag rejection, recovery ExecutionContext use, all-settled behavior, `Ref`/`Done` handling, held regular/`onBeat` processing, allowed control messages, and independent Pause.

### 9.11 Implement root loading, initialization, registration, and linking

- [ ] **Load and validate:** Read `(systemId, rootId)` and validate schema version, id, system, BaseActor versus ActorSystem kind, root ClassTags, and root type/tag metadata. Fail with a recovery or validation exception on root failure.
- [ ] **Build under hold:** Use registry construction logic and the internal configurator with the final system and `recoveryHold = true`; restore root data and run full `initialize()`/`onInit` before ordinary registration or parent/child linking.
- [ ] **Early visibility:** Ensure user `onInit` sees the final system but possibly no parent and no new recovered ordinary `actorRefs` entries. Keep pre-existing target-system entries visible and document that early external side effects are not transactional.
- [ ] **Initial-link primitive:** Implement the minimal parent/child attach and rollback needed for the root. Restrict `RegisterAsParent` to initial, approved recovery attachment.
- [ ] **Ordinary root:** Send its single tracked `Register(ref, effectiveTags)` ask during linking and await `Ref`; validate target system id and effective tags, then attach a nonempty persisted parent and corresponding child link.
- [ ] **ActorSystem root:** Validate synchronous self-registration/self-link and effective tags, then read its `actorRefs` manifest.
- [ ] **Root failure cleanup:** On initial root registration or link failure, close/unregister the root and fail before attempting any descendant.
- [ ] **Tests:** Cover load/validation failures, restoration order, early `onInit` order and visibility, ordinary root registration/tag/parent failures, ActorSystem self-link/tag failures, rollback, and proof that no descendants are attempted after root failure.

### 9.12 Implement member registration and initial linking primitives

- [ ] **Minimal linking only:** Reuse the root initial-link primitive for members, including attach rollback. Do not add general runtime parent replacement, reparenting coordinators, cycle detection, or cross-system moves.
- [ ] **Exactly one registration:** For every recovered non-root ordinary member, send one tracked `Register(ref, effectiveTags)` ask to the final ActorSystem during linking and await `Ref`. The ordinary root was registered in phase 9.11 and ActorSystem self-registration remains synchronous; never send a second ordinary `Register`.
- [ ] **Subtree ordering:** Make both registration and initial linking complete before a subtree member's own descendants are attempted, while allowing siblings to proceed in parallel.
- [ ] **Expected state:** Record expected parent/child/system/`actorRefs` links and effective tags from each member's `ActorData` in the shared live recovery context.
- [ ] **Interleaved controls:** Define how supported system messages during the hold are represented for final validation; retain latest-control-wins for allowed non-topology changes.
- [ ] **Tests:** Cover initial attach and rollback, effective-tag registration, exactly one acknowledged Register with no `onInit` or duplicate registration, subtree ordering, parallel siblings, expected-state recording, interleaved controls, and preservation of pre-existing target actors.

### 9.13 Recover whole-system and subtree members

- [ ] **Whole-system manifest:** Use root `ActorData.actorRefs`, skip `rootId`, and send `Recover(memberId, recursive = false)` for each non-root member in parallel with the root as final system.
- [ ] **Whole-system initialization:** Build and initialize every member under hold with recovery-time auto-registration suppressed. Validate each manifest Msg key against the member's `ActorData.msgTag`; use member `ActorData.tags` as the sole restored-tag source and forbid id-only live placeholders.
- [ ] **Subtree recursion:** Send `Recover(childId, recursive = true)` through recovered roots/parents using persisted `children`, not an already-populated live recovered `actorRefs`. Build and initialize each child under hold with auto-registration suppressed.
- [ ] **Descendant ordering:** Invoke phase 9.12 linking and registration before each child's descendants; allow siblings in parallel and await operation-specific replies.
- [ ] **Non-root failure:** On tag-resolution, Msg-key validation, recovery, registration, or initial-link failure, close/omit the affected recovered subtree and log it. Continue unrelated members and allow overall root recovery to succeed.
- [ ] **Tests:** Cover both topologies, parallel recovery, root self-entry exclusion, no recovery-time ordinary `onInit` Register, exactly one linking Register per ordinary actor, effective tags differing from own tags and across members, manifest Msg-key mismatch, root versus non-root tag/registration failures, and unaffected pre-existing target actors.

### 9.14 Implement the final barrier, validation, activation, and cleanup

- [ ] **Barrier:** Wait for every recovery, registration, and linking operation to settle, including every `Register` ask, before validation or activation.
- [ ] **Validation:** Compare expected parent/child/system/`actorRefs` links and lifecycle state with the snapshot. Validate live registration tags against each recovered member's `ActorData.tags` and Msg keys against `children`/`actorRefs` manifests; never seek tags in the root manifest.
- [ ] **Late root failure:** On root mismatch or close, fail the whole future and close/unregister all newly recovered actors, including healthy non-roots. Never close pre-existing target systems or parents.
- [ ] **Late non-root failure:** Close/omit the affected member and recovered dependents whose links become invalid; continue unrelated healthy members and permit overall success. Keep allowed non-topology changes latest-control-wins.
- [ ] **Activation:** After the barrier, clear `recoveryHold` root-first/breadth-first through actor control messages. Let regular processing and `onBeat` follow independent paused state; activation must not override an independent Pause.
- [ ] **Activation failure:** Close/omit and log a late non-root activation failure. On late root failure, fail and close all remaining recovered actors.
- [ ] **Completion:** Complete the root future only after activation attempts finish. Return the typed root despite non-root omissions; return an exception, not a total report, on failure.
- [ ] **Tests:** Cover barrier waiting, final tag/Msg-key/link/lifecycle validation, root versus non-root mismatch cleanup, late root close-all, invalid-dependent cleanup, pre-existing target/parent survival, interleaved controls, root-first activation, independent Pause, late activation failures, and partial success without a report.

### 9.15 Replace Spawn with `Spawn(ActorData)`

- [ ] **Message shape:** Replace current same-type Spawn with the probed `Spawn(data, executionContext = None)(using RecoveryRegistry)` shape for ordinary parents only; keep ActorSystem refusal.
- [ ] **Assembly data:** Supply id, state, behavior/lifecycle ids, heartbeat, effective tags, dispatch, and `persistOnClose` through shared `ActorAssembly`.
- [ ] **Receiver-linked creation:** Let the receiver supply parent and final system and add the Child tag. Attach before initialization and answer the ask with `Ref`.
- [ ] **Template validation:** Validate version, type, state, and tags. Require `isSystem = false`, empty `children`/`actorRefs`/`systems`, `data.system == receiver.system.id`, and empty `data.parent` or `data.parent == receiver.id`.
- [ ] **Ids:** Generate a fresh id for empty `data.id`; fail a duplicate id with `InvalidId`.
- [ ] **Execution context:** Keep `executionContext` as an optional live, non-persisted normal-creation override. If absent, use the operation/receiver caller ExecutionContext. Recovery always uses the recovery caller ExecutionContext for non-serial actors and never restores the original one.
- [ ] **Tests:** Cover heterogeneous registry construction, every template validation, id generation and duplicates, optional ExecutionContext, initialization after attachment, `Ref` response, ActorSystem refusal, and ActorAssembly equivalence.

### 9.16 Audit retained mechanics, accepted limitations, and non-goals

- [ ] **Serializers and replies:** Keep `Serializer[T]` String-based and existing default serializers; keep core dependency-free. Return `Ref` where registration/Spawn produces a reference and `Done` for completion-only operations; fire-and-forget `tell` remains unacknowledged.
- [ ] **Behavior mechanics:** Verify top-first persistence and bottom-first rebuilding, warn/skip for individual missing behavior ids, default heartbeat fallback with warning, and construction-time recreation of instance-owned temporary handlers.
- [ ] **Recovered runtime state:** Verify `persistOnClose` and `useSerialDispatch` restoration, empty recovered queues, no persisted paused state or pending asks/promises, and an unpaused start unless independent control messages pause actors during recovery.
- [ ] **Accepted limitations:** Keep live queue/in-flight omission, per-actor non-atomic cutoffs and best-effort topology changes, early `onInit` side effects and pre-link registry invisibility, own/effective tag collapse, log-only persistence failure, lack of generation proof, ClassTag key collisions, and immediate duplicate outcome hiding explicit in tests or documentation where observable.
- [ ] **Non-goal guardrails:** Add no fresh-process recovery, peer/remote communication or `systems` restoration, arbitrary user-held ref recovery, network or SystemMsg/LogMsg serializers, regular/system message persistence or replay, finding 9, inline v1 adaptation, original custom parallel ExecutionContext restoration, total/partial reports, global live registries, guaranteed generation GC, general reparenting, or cross-system moves.
- [ ] **Error channel:** Review new production code for throws; report validation and asynchronous failures through `Try`, `Failure`, failed `CloseableFuture`s, or `InvalidState` responses as specified.
- [ ] **Regression tests:** Run focused suites for retained mechanics that v2 does not intentionally change.

### 9.17 Run final acceptance and report evidence

- [ ] Map every section 8 acceptance bullet to executed test or probe evidence; do not mark the feature complete with an unrun acceptance item.
- [ ] Re-run `tools/probe` for ActorSystem self-link and every conceptual public signature after the final code changes.
- [ ] Run `tools/check --clean` and require **0 errors and 0 warnings**.
- [ ] Run focused actors suites, then `tools/testsuite --all` because actor, system, and lifecycle changes are cross-cutting.
- [ ] Run `tools/doc-refs`, `tools/spec-graph validate`, and `tools/session-tag check` for this document.
- [ ] Use `tools/ab` for critical regressions where practical.
- [ ] Update this document with final probed signatures and verification results. Change its implementation status only after the implementation and every acceptance criterion are complete; explicitly report any check that could not be run.
