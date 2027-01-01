<!-- vibe-session: 854dfc5e-8e01-8b55-a936-5c0b7ac06295 -->
# Persistence v2 — implementation specification

**Status:** approved design; implementation in progress.This document records both the target behavior and completed-phase evidence. It is the **only source of truth for Persistence v2 implementation**. Earlier drafts, session task-specs, and interview notes are historical and are not alternative requirements.


## 1. Purpose and boundaries
Persistence v1 snapshots (ie. persists) and recovers one actor at a time. V2 extends that model to the whole actor system or a hierarchy of parents and children actors. Persisting may happen on two occasions: when the system is closed or on demand, when a special system message arrives. Recovery recreates first the original actors and then the connections between them.

The confirmed boundaries are:

- **Capture scope:** One `ActorSystem` and its registered actors, or one ordinary actor and its
  descendant subtree. A single actor or a partial hierarchy is a valid scope.
- **Runtime:** Same-JVM onl. One actor system works in one app, in one JVM, by definition. Persistence and recovery do not attempt to reach other actor systems - the connections between actor systems are maintained through identifiers kept in `ActorPath`, not JVM references.
- **Root rule:** The actor supplied to coordinated persistence is the root of the captured scope. An ordinary actor is treated as the top parent of that subtree; an `ActorSystem` is treated as the main system. The operation does not ascend to a higher root.
- **Topology:** Local parent/child/system relationships only. Peer or remote systems and arbitrary
  actor references held in user state or behavior closures are out of scope.
- **Identity:** Actor ids are unique within one actor system. Since persistence/recovery is per actor system at most (or its part), it ensures uniqueness of actor ids throughout the procedure.
- **Storage:** Defined by the user, but we assume and strongly suggest to the user that each actor data should be persisted in a separate file or another separate storage entity that allows for parallel persistence of multiple actors.
- **System required:** Every actor belongs to an `ActorSystem`. `Actor.system` is mandatory and `ActorSystem.system == this`. Multiple local ActorSystems may exist in one JVM.
- **Consistency:** Capture and recovery are best-effort and parallel where possible. Persistence/recovery operations are not atomic.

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
  tags: Set[String],                            // effective registration tags
  useSerialDispatch: Boolean,
  persistOnClose: Boolean,
  isSystem: Boolean,
  actorRefs: Set[(ActorId, String)],             // registry member id and Msg class-tag
  systems: Set[ActorId]                         // peer ids; persisted but not recovered in v2 (postponed to v3)
)
```

### 2.2 Field and validation rules:

- An ActorSystem record has `isSystem = true` and `system == id`; an ordinary record has `isSystem = false`.
- `isSystem` is sufficient because `BaseActor` construction is package-private and ActorSystem is the only production subclass. LogActor remains a BaseActor alias with its own type metadata.
- `tags` is the effective registration-tag set: the ActorSystem registry entry's tags when an entry exists at capture, otherwise the actor's own tags. The same set is restored to the recovered actor and used by its recovery registration; ordinary actors receive it through exactly one linking `Register` ask. Capturing it requires internal ActorSystem registry access.
- `actorRefs` is the ActorSystem root's registry manifest: member id and Msg class-tag only, including the system's own self-entry, with no tags. Whole-system recovery uses it for membership and Msg-key validation, validates but skips the root self-entry during member fan-out, and populates live `actorRefs` later through acknowledged linking `Register` asks.
- `systems` contains peer ids only. Peer tags, live `RemoteSystem` instances, and peer connections are not restored (this functionality is postponed to v3).
- Original actors compute `msgTag` and `stateTag` through a shared `TypeKey` helper from `ClassTag` runtime class names. Original construction does not need a registry merely to compute these keys. Erased generic arguments and identical class names from different classloaders are accepted limitations; non-generic protocols remain recommended.

### 2.3 Simplifications in design from v1

- The `system` field is removed. Every regular actor is recovered in presence of an actor system that becomes the actor system of the recovered actor.
- The actor system is recovered by a special `recoverSystem` method that do not require another actor system to be present and returns a new one.
- We no longer persist messages. Instead, we postpone persistence of an actor until the end of processing of all the messages that are currently in the queue or until a given timeout. Assuming that all messages are processed, the persistence will take place when the message queues are empty. This should help maintain consistency and also make the procedure quicker and easier to parallelize.
- The `system: Option[ActorSystem]` reference in `BaseActor` and elsewhere becomes `system: ActorSystem` - it stops being optional. The reason: Recovery of connections is possible only if the recovered actor has access to other actors references. Those references are by design kept in the connected `ActorSystem`. Therefore, each actor must either be an actor system (and then `system == this`) or have a JVM reference to it. (This should also become a new check in verification of recovered `ActorData`).
- Let's ewrite `SystemMsg.Spawn` so that it carries `ActorData` and remove the fields that are now redundant.
- `Serializer[Msg]` is removed from actor and builder context bounds. `ClassTag[Msg]` and `ClassTag[State]`/`Serializer[State]` remain. Root ClassTag checks have the same erasure limits as class-name keys.

## 3. Persistence semantics

### 3.1 Persistence procedure
1. Same as in v1 and updated with changes mentioned above in "Simplifications in design from v1".
2. Persistence consistency is of low priority. The ability to persist multiple actors in parallel becomes more important. We may describe the actor persistence as "best effort".
3. Redundancy is handled gracefully. If a second request for persistence comes while the persistence is already in progress - or after, but when we are still sure that no change happened in-between and so new persistence is not necessary - such request is ignored.
4. There are two ways to start the persistence procedure but when started, the procedure is the same.

### 3.2 Persistence on shutdown
This is the planned-shutdown/restart path, not crash recovery.

1. A caller or coordinator initiates shutdown, either directly by calling "close()" or via a system message.
2. The actor is paused so no new messages can be received. (an innovation - before it was not needed).
3. The shutdown is scheduled for after all the remaining messages (both system and regular) are processed. (an innovation - for now, it happens immediately; look below to "Implementation hints" for a suggestion how to implement the postponing)
4. If for whatever reason there are still messages in the queues when the shutdown happens, they are getting failed. They will not be persisted.
5. Initiating persistence of all sub-actors (whether actor refs in ActorSystem or children) is handled by the current shutdown procedure: the actor system initiates shutdown of all its registered actors and the parent actor initiates shutdown of all its children. All these sub-actors persist on shutdown just as the system/parent.
6. After the actor is closed, all subsequent persistence requests are ignored.
7. Failing to persist one actor does not invalidate the whole operation. The failure is logged. Shutdown requests to registered actors / children are being sent anyway.

### 3.3 Persistence on request through `SystemMsg.Persist`
1. `SystemMsg.Persist` does **not** initiate coordinated shutdown. It triggers best-effort in-place persistence while the actors continue running, with a weaker consistency guarantee than the coordinated path.
2. The top actor that receives the message is responsible to broadcast it to others. The same root rule: an actor system sends `SystemMsg.Persist` to all its registered sub-actors, an ordinary actor sends it to all its children.
3. The shutdown is scheduled for after all the remaining messages (both system and regular) are processed. (an innovation - for now, it happens immediately; look below to "Implementation hints" for a suggestion how to implement the postponing)
4. If for whatever reason there are still messages in the queues when the shutdown happens, they are getting failed. They will not be persisted.
5. Failing to persist one actor does not invalidate the whole operation. The failure is logged.
6. If `SystemMsg.Persist` is received through `ask`, it returns `SystemMsg.Done` on success, and the error on failure.

### 3.4 Persistence implementation hints and handling of duplicate persistence requests
1. Introduce `@volatile protected var isPersisted: Boolean = false` in `BaseActor`.
2. `isPersisted` is set to `true` at the **start** of the persistence procedure.
3. It is switched back to `false` if persistence fails.
4. It is also switched back to false at the start of the next message processing.
5. While `isPersisted == true`, a new incoming persistence request - whether on shutdown or on demand - is ignored and treated as successful.
6. One possible way to trigger persistence as a response of processing `SystemMsg.Persist` is to have another new field, `private var persistPromise: Option[Promise[Unit]] = None`. A new `persistPromise` is created when the `Persist` message is processed. Later, at the end of processing of all messages, the actor checks if there is `Some(persistPromise)` waiting to be fulfilled. If yes, the persistence is triggered and at the end of it, `persistPromise.complete` is called, and then `persistPromise` variable is set to `None` again.


### 3.5 Coordinated shutdown sequence
1. **Drain while running.** Actors accept and process all new regular sends while existing regular and system queues drain toward empty/no in-flight processing or a shared bounded timeout. Sustained senders can postpone completion. Existing system messages drain; essential system/control messages remain accepted.
2. **Pause at the cutoff.** Pause each actor and reject new regular sends. There is no sender tagging and no internal-versus-external drain-send distinction. Cutoffs are per actor and best-effort, not an atomic network cut.
3. **Already paused.** An actor already paused at shutdown start stays paused. It receives no special drain and no temporary unpause. Regular leftovers fail at the cutoff, then the operation continues.
4. **Pause failure.** Log pause/onPause failure and enter a separate capturing state that rejects new regular sends and stops new regular polling. Capture proceeds best-effort; an already in-flight behavior may finish during copy.
5. **Root `onClose`.** After the shared cutoff, run root `onClose` first. Root `onClose` failure skips root capture and teardown; members continue best-effort and the root operation fails after all operations settle.
6. **Member `onClose`.** Run member `onClose` callbacks in parallel. A non-root failure aborts only that member's capture and teardown. Messages emitted by any `onClose` are not drained and may fail or be omitted. Rollback cannot undo processed messages, failed leftovers, or user callback side effects.
7. **Capture.** Run all eligible captures in parallel under the pause/capturing state. Store actor fields only, never queues. Persistence failure is logged and does not prevent shutdown or fail close by itself.
8. **Teardown and completion.** Run all eligible teardown operations in parallel, mark actors closed, and perform current cleanup. The root coordinator uses all-settled accumulation and completes only after every member operation settles. Persistence requests after close are ignored.

Topology changes during drain are best-effort and may produce omitted or failed members. Persistence failure is log-only under the no-total-report model; callers must inspect logs and the backend before attempting recovery.

### 3.6 Persistence failure report

* Persistence works in parallel per actor, returning `Try[Unit]` which informs if it was sucessful or why the persistence of a given actor failed. There is no total report.

## 4 Recovery procedure
1. Two modes: (1) it can be started on the application initialization if we know the actorId of the actor system we want to recover, or (2) on demand through `SystemMsg.Recover(actorId)` system message.
2. Recovery returns typed roots: `CloseableFuture[BaseActor[Msg, State]]` for an ordinary root and `CloseableFuture[ActorSystem[Msg]]` for a system. There is no total recovery report or structured partial-report  channel. 
3. Synchronous backend calls run on the recovery ExecutionContext. Coordination uses custom all-settled accumulation, not the fail-fast/close-others default `CloseableFuture.sequence`. Root failure fails with a recovery or validation exception. Non-root failure is logged and omitted. 
4. Every registration, recovery, and linking step that needs confirmation uses `ask` and awaits its operation-specific reply. Use `Ref` when a reference is produced and `Done` when only completion is confirmed; do not assume a universal `Done`. Fire-and-forget tells can be reordered and are not proof of registration, linking, or recovery.

### 4.1 On initialization
1. Recovers the new `Persistence.recoverSystem[Msg](systemId)` method that returns `CloseableFuture[ActorSystem[Msg]]` with the actor system identifier provided by the user. The recovery attempts to recreate the whole system.
2. If the actor system is recovered but sub-actors or relationships fail, recovery succeeds and returns the actor system reference.
3. The actor system is recovered first, before any other sub-actor. If it cannot be recovered, the procedure fails and returns a failed closeable future with the error.
4. To recover sub-actors, the procedure uses the `actorRefs` identifiers of the already recovered actor system. The recovery of each is triggered in parallel. The recovered sub-actors return their `ActorRef` references. `SystemMsg.Recover(actorId, recursive = false)` is used, where `recursive` is a flag that indicated if the recovery procedure should be used recursively for the children of the given actor (`false` when the recovery procedure is done through the actore system).
5. After all actors are recovered, the procedure pairs the received `ActorRef`s with their `ActorData` and uses identifiers for the parent and the children found in `ActorData` to restore the given parent-child connections between the actors.
6. `SystemMsg.registerAsChild(childRef)` system message is sent to the parent to set a recovered child.
7. A new `SystemMsg.registerAsParent(parentRef)` system message is sent to a chiold to set a recovered parent.
8. Ensure that `SystemMsg.register(ref)` is sent back to the actor system from each recovered sub-actor. This should work already in v1.
9. Each system message is sent through `ask` and returned `CloseableFuture`s are united. The system wait for them to finish, and then updates the closeable future produced by `recoverSystem` as successful and returning the actor system. If some of them failed, the failure is logged, but the final result is still successful.

### 4.2 On demand through `SystemMsg.Recover(actorId, recursive)`
1. Recovery uses the existing `Persistence.recover[Msg, State](actorId)` entry point, with the top parent ctor identifier provided by the user and returns `CloseableFuture[BaseActor[Msg, State]]` (a change from v1). The recovery attempts to recreate the sub-hierarchy with the given actor on top.
2. In a case when the top actor is `ActorSystem`, the procedure switches to `recoverSystem` and then casts the resulting `ActorSystem` reference to `BaseActor`.
3. If the top actor is not `ActorSystem`, it means the recovery needs to be recursive: First, the given actor is recovered as in v1, then the procedure goes through the collections of its childrens' identifiers, and sends to the recovered actor a bunch of system messages `SystemMsg.Recover(childId, recursive = true)` so that it may start the recovery procedure for its own children.
4. The child's recovery ends with recreating the connection between the parent and the child, and sending again `SystemMsg.Recover(childId, recursive = true)` to the child.
   5`SystemMsg.Recover(childId, recursive = true)` is sent through "ask". The produced closeable future finishes when the sub-recovery ends, either successfully or with a failure.
6. In a rare case when the top actor receives `SystemMsg.Recover(childId, recursive = false)`, the top actor does not attempt to recover its children.
7. Ensure that `SystemMsg.register(ref)` is sent back to the actor system from each recovered sub-actor. This should work already in v1.
8. Each system message is sent through `ask` and returned `CloseableFuture`s are united. The system wait for them to finish, and then updates the closeable future produced by `recoverSystem` as successful and returning the actor system. If some of them failed, the failure is logged, but the final result is still successful.

## 5 Scheduled for later (v3)

- v3 will concern communication between different actor systems, including restart of that communication after serialization and recovery of an actor system.
- Serializers for `SystemMsg` and `LogMsg`. Those messages will not be persisted, but the serializers will be used for network transport. This is not itself part of the confirmed v2 scope.
- Gradually, we rely more and more on such volatile variables to check the lifecycle of the actor. In v3, we may think of switching to signals instead - it should improve safety.
- `SystemMsg.Restart` - a new system message that triggers serialization and closing the receiver actor, followed immediately by its recovery.

---

## TODO: Implementation roadmap

### Phase 0: Simplifications -- DONE
* I removed `Serializer` context bound from `Msg` everywhere.
* I switched from `Actor[Msg, State] & Closeable & Pausable` to simply `BaseActor[Msg, State]` everywhere.
* I create a default ActorSystem instance (`ActorSystem.defSystem`) and made `system` obligatory. A single actor can be still created as if nothing changed - it uses `defSystem`. As a result, the logic for routing a message to the right actor became simpler.

### Phase 1: Implement the `ActorData` v2 schema and validation -- DONE
* I have cut down the verification to only a few most important fields and changed the result to `Try[ActorData]`. There is no point verifying fields that by design have to be valid.

