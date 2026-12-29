package io.github.makingthematrix.signals3.actors

import io.github.makingthematrix.signals3.actors.Actor.defBeat
import io.github.makingthematrix.signals3.actors.ActorId.*
import io.github.makingthematrix.signals3.*
import io.github.makingthematrix.signals3.Behaviors.{PF, TF}

import scala.concurrent.ExecutionContext
import scala.concurrent.duration.*
import scala.reflect.ClassTag

/**
  * A builder for creating and configuring Actor instances.
  *
  * ActorBuilder provides a way to construct actors by chaining configuration methods.
  * It supports setting the actor's ID, initial state, pbehIds, heartbeat strategy, initialization
  * callbacks, dispatch mode, execution context, parent actor, and actor system.
  *
  * The builder pattern allows for optional and conditional configuration through methods like
  * `withIdIf`, `withStateIf`, etc., which apply settings based on boolean predicates.
  *
  * All behaviors are configured ''by id'': the builder holds only the ids of functions registered
  * beforehand in the [[Behaviors]] library. The sugar methods register their functions in `Behaviors`
  * under generated ids and then work on those ids - the generated ids are readable afterwards through
  * the id fields (`pbehIds`, `onInitIds`, `onBeatIds`, `onPauseIds`, ...), so the user can unregister
  * them manually when the actor is no longer needed. One exception: the functions registered
  * through `addOnBeatTF`/`TFs` are only adapted (with the built actor as the argument) and registered
  * at build time, so their ids are not visible on the builder - register them in `Behaviors`
  * yourself and use `addOnBeats` if you need them.
  *
  * The heartbeat is also configured ''by id'': the builder holds a [[HeartBeatId]], not a
  * [[HeartBeatStrategy]]. `withHeartbeat(strategy)` registers the strategy in [[HeartBeatStrategy]]
  * (custom strategies go into the registry under a generated id; `Linear`/`Reactive` serialize
  * directly) and keeps only the returned id. The strategy is resolved from the id at build time —
  * this is what makes the builder serializable through [[ActorData]] for persistence.
  *
  * The sugar naming encodes the type of the registered function. The `F`/`Fs` variants
  * (`addOnInitF`/`Fs`, `addOnPauseF`/`Fs`, `addOnUnpauseF`/`Fs`, `addOnCloseF`/`Fs`) register
  * [[Behaviors.Beh]]-like functions of the type `() => Any`, which run on the lifecycle event alone.
  * The `TF`/`TFs` variants (`addOnBeatTF`/`TFs`, and `withBehaviorPF`/`PFs` for the message
  * behaviors) register functions which ALSO receive the actor.
  *
  * The id fields are `Set`s: an id is present at most once (adding an already present
  * id is silently ignored), and there is ''no guaranteed relative order'' among the behaviors
  * configured through the builder. Behaviors added to the actor at runtime (through system
  * messages) still take over the processing from the earlier ones - see `BaseActor.setBehavior`.
  *
  * @tparam Msg   The declared protocol of the actor being built, independent of its parent's or system's
  *               protocol. Use the root for a hierarchy; see Message types in [[Actor]].
  * @tparam State The type of internal state maintained by the actor
  */
final class ActorBuilder[Msg : {ClassTag, Serializer}, State : {ClassTag, Serializer}] (
	                                                           val id: ActorId,
	                                                           val state: State,
	                                                           val pbehId: PBehId = PBehId.Empty,
	                                                           val heartbeatId: HeartBeatId = defBeat.toId,
	                                                           val onInitIds: Set[BehId | TBehId] = Set.empty,
	                                                           val onInitFailIds: Set[FailId] = Set.empty,
	                                                           val useSerialDispatch: Boolean = false,
	                                                           val executionContext: Option[ExecutionContext] = None,
	                                                           val tags: Set[ActorTag] = Set.empty,
	                                                           val onBeatIds: Set[TBehId] = Set.empty,
	                                                           val onBeatFailIds: Set[FailId] = Set.empty,
	                                                           val parent: Option[ActorRef[?]] = None,
	                                                           val system: Option[ActorSystem[?]] = None,
	                                                           val onPauseIds: Set[BehId | TBehId] = Set.empty,
	                                                           val onPauseFailIds: Set[FailId] = Set.empty,
	                                                           val onUnpauseIds: Set[BehId | TBehId] = Set.empty,
	                                                           val onUnpauseFailIds: Set[FailId] = Set.empty,
	                                                           val onCloseIds: Set[BehId | TBehId] = Set.empty,
	                                                           val onCloseFailIds: Set[FailId] = Set.empty,
	                                                           val beatFuncs: List[TF[Msg, State]] = Nil,
	                                                           val persistOnClose: Boolean = false) {

  // The single point of copying all the fields - every `with*` method goes through it,
  // so no field can be accidentally dropped on the way.
  private def copy(id: ActorId = id,
                   state: State = state,
                   pbehId: PBehId = pbehId,
                   heartbeatId: HeartBeatId = heartbeatId,
                   onInitIds: Set[BehId | TBehId] = onInitIds,
                   onInitFailIds: Set[FailId] = onInitFailIds,
                   useSerialDispatch: Boolean = useSerialDispatch,
                   executionContext: Option[ExecutionContext] = executionContext,
                   tags: Set[ActorTag] = tags,
                   onBeatIds: Set[TBehId] = onBeatIds,
                   onBeatFailIds: Set[FailId] = onBeatFailIds,
                   parent: Option[ActorRef[?]] = parent,
                   system: Option[ActorSystem[?]] = system,
                   onPauseIds: Set[BehId | TBehId] = onPauseIds,
                   onPauseFailIds: Set[FailId] = onPauseFailIds,
                   onUnpauseIds: Set[BehId | TBehId] = onUnpauseIds,
                   onUnpauseFailIds: Set[FailId] = onUnpauseFailIds,
                   onCloseIds: Set[BehId | TBehId] = onCloseIds,
                   onCloseFailIds: Set[FailId] = onCloseFailIds,
                   beatFuncs: List[TF[Msg, State]] = beatFuncs,
                   persistOnClose: Boolean = persistOnClose
                  ): ActorBuilder[Msg, State] =
    new ActorBuilder(id, state, pbehId, heartbeatId, onInitIds, onInitFailIds, useSerialDispatch, executionContext,
      tags, onBeatIds, onBeatFailIds, parent, system, onPauseIds, onPauseFailIds, onUnpauseIds, onUnpauseFailIds,
      onCloseIds, onCloseFailIds, beatFuncs, persistOnClose)

  /**
    * Sets the id of the actor.
    *
    * @param newId The new id
    * @return A new builder with the new id
    */
  inline def withId(newId: ActorId): ActorBuilder[Msg, State] = copy(id = newId)

  inline def withIdIf(p: => Boolean, newId: => ActorId): ActorBuilder[Msg, State] =
    if (p) withId(newId) else this

  inline def withIdIf(p: => Boolean, newId: => ActorId, orElse: => ActorId): ActorBuilder[Msg, State] =
    withId(if (p) newId else orElse)

  /**
   * Sets the initial state of the actor.
   *
   * @param newState The new initial state
   * @return A new builder with the updated state
   */
  inline def withState(newState: State): ActorBuilder[Msg, State] = copy(state = newState)

  inline def withStateIf(p: => Boolean, newState: => State): ActorBuilder[Msg, State] =
    if (p) withState(newState) else this

  inline def withStateIf(p: => Boolean, newState: => State, orElse: => State): ActorBuilder[Msg, State] =
    withState(if (p) newState else orElse)

  /**
   * Adds a behavior by the id of a partial behavior registered in [[Behaviors]].
   * The id is kept in a set: there is no guaranteed relative order among the behaviors configured
   * through the builder, and adding an already present id is silently ignored.
   *
   * @param pbehId The id of the behavior.
   * @return A new builder with the added behavior
   */
  inline def setBehavior(pbehId: PBehId): ActorBuilder[Msg, State] = copy(pbehId = pbehId)

  inline def setBehaviorIf(p: => Boolean, pbehId: => PBehId): ActorBuilder[Msg, State] =
    if (p) setBehavior(pbehId) else this

  inline def setBehaviorIf(p: => Boolean, pbehId: => PBehId, orElse: => PBehId): ActorBuilder[Msg, State] =
    setBehavior(if (p) pbehId else orElse)

  /**
   * Registers a partial behavior in [[Behaviors]] under a generated id and adds that id to the builder.
   * The generated id is readable afterwards through `pbehId`.
   *
   * @param pf The partial function which tries to process an incoming message.
   * @return A new builder with the added behavior
   */
  inline def setBehaviorPF(pf: PF[Msg, State]): ActorBuilder[Msg, State] =
    copy(pbehId = Behaviors.registerPF(pf))
	
  /**
   * Sets the heartbeat strategy. The strategy is registered in [[HeartBeatStrategy]] (custom
   * strategies are added to the registry under a generated id; `Linear`/`Reactive` are
   * serialized directly) and only its [[HeartBeatId]] is kept on the builder — the strategy
   * itself is resolved from the id at build time, so the builder can be persisted and restored
   * through [[ActorData]] without holding a strategy reference.
   *
   * Note: a custom strategy registered here stays in the global [[HeartBeatStrategy]] registry
   * — it is never unregistered automatically, so it remains resolvable for the actor's lifetime
   * and across persistence recovery. The id is readable through `heartbeatId` if manual
   * cleanup is ever needed. This follows the same precedent as behavior ids in [[Behaviors]].
   *
   * @param newHeartbeat The heartbeat strategy to use
   * @return A new builder with the updated heartbeat id
   */
  inline def withHeartbeat(newHeartbeat: HeartBeatStrategy): ActorBuilder[Msg, State] =
    copy(heartbeatId = HeartBeatStrategy.register(newHeartbeat))

  /**
   * Sets the heartbeat by id directly, without registering a strategy. Use this when recovering
   * an actor from [[ActorData]] — the id comes from the persisted snapshot and is resolved to
   * a strategy at build time. An unresolvable id falls back to [[Actor.defBeat]] with a warning.
   *
   * @param newHeartbeatId The heartbeat id to use
   * @return A new builder with the updated heartbeat id
   */
  inline def withHeartbeatId(newHeartbeatId: HeartBeatId): ActorBuilder[Msg, State] =
    copy(heartbeatId = newHeartbeatId)

  inline def withHeartbeatIf(p: => Boolean, newHeartbeat: => HeartBeatStrategy): ActorBuilder[Msg, State] =
    if (p) withHeartbeat(newHeartbeat) else this

  inline def withHeartbeatIf(p: => Boolean, newHeartbeat: => HeartBeatStrategy, orElse: => HeartBeatStrategy): ActorBuilder[Msg, State] =
    withHeartbeat(if (p) newHeartbeat else orElse)

  /**
   * Sets a linear heartbeat strategy with the specified interval.
   *
   * @param ms The interval in milliseconds
   * @return A new builder with the linear heartbeat strategy
   */
  inline def withLinearHeartbeat(ms: Long): ActorBuilder[Msg, State] =
    withHeartbeat(HeartBeatStrategy.Linear(ms.millis))

  /**
   * Sets a reactive heartbeat strategy.
   *
   * @param shortMs  The interval between a new message coming and the processing
   * @param longMs  The interval between processings when the messages queues are empty
   * @return A new builder with the reactive heartbeat strategy
   */
  inline def withReactiveHeartbeat(shortMs: Long, longMs: Long): ActorBuilder[Msg, State] =
    withHeartbeat(HeartBeatStrategy.Reactive(shortMs.millis, longMs.millis))

  /**
   * Sets the ids of the initialization behaviors - functions registered in [[Behaviors]]
   * which will run when the actor is initialized.
   *
   * @param newInitIds The ids of the behaviors to call on initialization
   * @return A new builder with the initialization behaviors
   */
  inline def addOnInits(newInitIds: Iterable[BehId | TBehId]): ActorBuilder[Msg, State] =
    copy(onInitIds = onInitIds ++ newInitIds)

  /**
   * Registers an initialization function: it is registered in [[Behaviors]] under a generated id
   * and that id is added to the init ids (readable through `onInitIds`).
   *
   * @param f The function to run when the actor is initialized.
   * @return A new builder with the initialization function
   */
  inline def addOnInitF(f: () => Any): ActorBuilder[Msg, State] = addOnInit(Behaviors.registerF(f, "onInit"))

  /**
   * Registers a collection of initialization functions: each function is registered in [[Behaviors]]
   * under a generated id and the ids are added to the init ids, with no guaranteed relative order among them.
   * The ids are readable through `onInitIds`.
   *
   * @param fs The functions to run when the actor is initialized.
   * @return A new builder with the initialization functions
   */
  inline def addOnInitFs(fs: Iterable[() => Any]): ActorBuilder[Msg, State] =
	  addOnInits(fs.map(Behaviors.registerF(_, "onInit")))

  inline def addOnInitsIf(p: => Boolean, newInitIds: Iterable[BehId | TBehId]): ActorBuilder[Msg, State] =
    if (p) addOnInits(newInitIds) else this

  inline def addOnInitsIf(p: => Boolean, newInitIds: Iterable[BehId | TBehId], orElse: => Iterable[BehId | TBehId]): ActorBuilder[Msg, State] =
    addOnInits(if (p) newInitIds else orElse)

  inline def addOnInit(behId: BehId | TBehId): ActorBuilder[Msg, State] = addOnInits(List(behId))
  inline def addOnInitIf(p: => Boolean, behId: BehId | TBehId): ActorBuilder[Msg, State] = addOnInitsIf(p, List(behId))
  inline def addOnInitIf(p: => Boolean, behId: BehId | TBehId, orElse: => BehId | TBehId): ActorBuilder[Msg, State] = addOnInitsIf(p, List(behId), List(orElse))

  inline def withNoInit(): ActorBuilder[Msg, State] = copy(onInitIds = Set.empty)

  inline def withNoInit(p: => Boolean): ActorBuilder[Msg, State] = if (p) withNoInit() else this

  // --- Init failure behaviors ---

  inline def addOnInitFailedIds(newIds: Iterable[FailId]): ActorBuilder[Msg, State] =
    copy(onInitFailIds = onInitFailIds ++ newIds)

  inline def addOnInitFailed(id: FailId): ActorBuilder[Msg, State] = addOnInitFailedIds(List(id))

  /** Registers an init failure function in [[Behaviors]] under a generated id and adds that id
    * to the init fail ids (readable through `onInitFailIds`). */
  inline def addOnInitFailedF(f: Throwable => Any): ActorBuilder[Msg, State] =
    addOnInitFailed(Behaviors.registerFailCase(f, "onInitFailed"))

  inline def withNoInitFailed(): ActorBuilder[Msg, State] = copy(onInitFailIds = Set.empty)

  /**
   * Sets the ids of the pause behaviors - functions registered in [[Behaviors]]
   * which will run every time the actor is paused.
   *
   * @param newPauseIds The ids of the behaviors to call on pause
   * @return A new builder with the pause behaviors
   */
  inline def addOnPauses(newPauseIds: Iterable[BehId | TBehId]): ActorBuilder[Msg, State] =
    copy(onPauseIds = onPauseIds ++ newPauseIds)

  inline def addOnPausesIf(p: => Boolean, newPauseIds: Iterable[BehId | TBehId]): ActorBuilder[Msg, State] =
    if (p) addOnPauses(newPauseIds) else this

  inline def addOnPausesIf(p: => Boolean, newPauseIds: Iterable[BehId | TBehId], orElse: => Iterable[BehId | TBehId]): ActorBuilder[Msg, State] =
    addOnPauses(if (p) newPauseIds else orElse)

  inline def addOnPause(pauseId: BehId | TBehId): ActorBuilder[Msg, State] = addOnPauses(List(pauseId))
  inline def addOnPauseIf(p: => Boolean, pauseId: BehId | TBehId): ActorBuilder[Msg, State] = addOnPausesIf(p, List(pauseId))
  inline def addOnPauseIf(p: => Boolean, pauseId: BehId | TBehId, orElse: => BehId | TBehId): ActorBuilder[Msg, State] =
    addOnPausesIf(p, List(pauseId), List(orElse))

  /**
   * Registers a pause behavior: the function is registered in [[Behaviors]] under a generated id
   * and that id is added to the pause ids (readable through `onPauseIds`).
   *
   * @param f The function to run every time the actor is paused.
   * @return A new builder with the pause behavior
   */
  inline def addOnPauseF(f: () => Any): ActorBuilder[Msg, State] = addOnPauseFs(List(f))

  /**
   * Registers a collection of pause behaviors: each function is registered in [[Behaviors]] under
   * a generated id and the ids are added to the pause ids, with no guaranteed relative order among
   * them. The ids are readable through `onPauseIds`.
   *
   * @param fs The functions to run every time the actor is paused.
   * @return A new builder with the pause behaviors
   */
  inline def addOnPauseFs(fs: Iterable[() => Any]): ActorBuilder[Msg, State] =
    copy(onPauseIds = onPauseIds ++ fs.map(Behaviors.registerF(_, "onPause")))

  inline def withNoPause(): ActorBuilder[Msg, State] = copy(onPauseIds = Set.empty)

  inline def withNoPause(p: => Boolean): ActorBuilder[Msg, State] =
    if (p) withNoPause() else this

  // --- Pause failure behaviors ---

  inline def addOnPauseFailedIds(newIds: Iterable[FailId]): ActorBuilder[Msg, State] =
    copy(onPauseFailIds = onPauseFailIds ++ newIds)

  inline def addOnPauseFailed(id: FailId): ActorBuilder[Msg, State] = addOnPauseFailedIds(List(id))

  inline def addOnPauseFailedF(f: Throwable => Any): ActorBuilder[Msg, State] =
    addOnPauseFailed(Behaviors.registerFailCase(f, "onPauseFailed"))

  inline def withNoPauseFailed(): ActorBuilder[Msg, State] = copy(onPauseFailIds = Set.empty)

  /**
   * Sets the ids of the unpause behaviors - functions registered in [[Behaviors]]
   * which will run every time the actor is unpaused.
   *
   * @param newUnpauseIds The ids of the behaviors to call on unpause
   * @return A new builder with the unpause behaviors
   */
  inline def addOnUnpauses(newUnpauseIds: Iterable[BehId | TBehId]): ActorBuilder[Msg, State] =
    copy(onUnpauseIds = onUnpauseIds ++ newUnpauseIds)

  inline def addOnUnpausesIf(p: => Boolean, newUnpauseIds: Iterable[BehId | TBehId]): ActorBuilder[Msg, State] =
    if (p) addOnUnpauses(newUnpauseIds) else this

  inline def addOnUnpausesIf(p: => Boolean, newUnpauseIds: Iterable[BehId | TBehId], orElse: => Iterable[BehId | TBehId]): ActorBuilder[Msg, State] =
    addOnUnpauses(if (p) newUnpauseIds else orElse)

  inline def addOnUnpause(unpauseId: BehId | TBehId): ActorBuilder[Msg, State] = addOnUnpauses(List(unpauseId))
  inline def addOnUnpauseIf(p: => Boolean, unpauseId: BehId | TBehId): ActorBuilder[Msg, State] = addOnUnpausesIf(p, List(unpauseId))
  inline def addOnUnpauseIf(p: => Boolean, unpauseId: BehId | TBehId, orElse: => BehId | TBehId): ActorBuilder[Msg, State] =
    addOnUnpausesIf(p, List(unpauseId), List(orElse))

  /**
   * Registers an unpause behavior: the function is registered in [[Behaviors]] under a generated id
   * and that id is added to the unpause ids (readable through `onUnpauseIds`).
   *
   * @param f The function to run every time the actor is unpaused.
   * @return A new builder with the unpause behavior
   */
  inline def addOnUnpauseF(f: () => Any): ActorBuilder[Msg, State] = addOnUnpauseFs(List(f))

  /**
   * Registers a collection of unpause behaviors: each function is registered in [[Behaviors]] under
   * a generated id and the ids are added to the unpause ids, with no guaranteed relative order among
   * them. The ids are readable through `onUnpauseIds`.
   *
   * @param fs The functions to run every time the actor is unpaused.
   * @return A new builder with the unpause behaviors
   */
  inline def addOnUnpauseFs(fs: Iterable[() => Any]): ActorBuilder[Msg, State] =
    copy(onUnpauseIds = onUnpauseIds ++ fs.map(Behaviors.registerF(_, "onUnpause")))

  inline def withNoUnpause(): ActorBuilder[Msg, State] = copy(onUnpauseIds = Set.empty)

  inline def withNoUnpause(p: => Boolean): ActorBuilder[Msg, State] =
    if (p) withNoUnpause() else this

  // --- Unpause failure behaviors ---

  inline def addOnUnpauseFailedIds(newIds: Iterable[FailId]): ActorBuilder[Msg, State] =
    copy(onUnpauseFailIds = onUnpauseFailIds ++ newIds)

  inline def addOnUnpauseFailed(id: FailId): ActorBuilder[Msg, State] = addOnUnpauseFailedIds(List(id))

  inline def addOnUnpauseFailedF(f: Throwable => Any): ActorBuilder[Msg, State] =
    addOnUnpauseFailed(Behaviors.registerFailCase(f, "onUnpauseFailed"))

  inline def withNoUnpauseFailed(): ActorBuilder[Msg, State] = copy(onUnpauseFailIds = Set.empty)

  /**
   * Sets the ids of the close behaviors - functions registered in [[Behaviors]]
   * which will run when the actor is closed.
   *
   * @param newCloseIds The ids of the behaviors to call on close
   * @return A new builder with the close behaviors
   */
  inline def addOnCloses(newCloseIds: Iterable[BehId | TBehId]): ActorBuilder[Msg, State] =
    copy(onCloseIds = onCloseIds ++ newCloseIds)

  inline def addOnClosesIf(p: => Boolean, newCloseIds: Iterable[BehId | TBehId]): ActorBuilder[Msg, State] =
    if (p) addOnCloses(newCloseIds) else this

  inline def addOnClosesIf(p: => Boolean, newCloseIds: Iterable[BehId | TBehId], orElse: => Iterable[BehId | TBehId]): ActorBuilder[Msg, State] =
    addOnCloses(if (p) newCloseIds else orElse)

  inline def addOnClose(closeId: BehId | TBehId): ActorBuilder[Msg, State] = addOnCloses(List(closeId))
  inline def addOnCloseIf(p: => Boolean, closeId: BehId | TBehId): ActorBuilder[Msg, State] = addOnClosesIf(p, List(closeId))
  inline def addOnCloseIf(p: => Boolean, closeId: BehId | TBehId, orElse: => BehId | TBehId): ActorBuilder[Msg, State] =
    addOnClosesIf(p, List(closeId), List(orElse))

  /**
   * Registers a close behavior: the function is registered in [[Behaviors]] under a generated id
   * and that id is added to the close ids (readable through `onCloseIds`).
   *
   * @param f The function to run when the actor is closed.
   * @return A new builder with the close behavior
   */
  inline def addOnCloseF(f: () => Any): ActorBuilder[Msg, State] = addOnCloseFs(List(f))

  /**
   * Registers a collection of close behaviors: each function is registered in [[Behaviors]] under
   * a generated id and the ids are added to the close ids, with no guaranteed relative order among
   * them. The ids are readable through `onCloseIds`.
   *
   * @param fs The functions to run when the actor is closed.
   * @return A new builder with the close behaviors
   */
  inline def addOnCloseFs(fs: Iterable[() => Any]): ActorBuilder[Msg, State] =
    copy(onCloseIds = onCloseIds ++ fs.map(Behaviors.registerF(_, "onClose")))

  inline def withNoClose(): ActorBuilder[Msg, State] = copy(onCloseIds = Set.empty)

  inline def withNoClose(p: => Boolean): ActorBuilder[Msg, State] =
    if (p) withNoClose() else this

  // --- Close failure behaviors ---

  inline def addOnCloseFailedIds(newIds: Iterable[FailId]): ActorBuilder[Msg, State] =
    copy(onCloseFailIds = onCloseFailIds ++ newIds)

  inline def addOnCloseFailed(id: FailId): ActorBuilder[Msg, State] = addOnCloseFailedIds(List(id))

  inline def addOnCloseFailedF(f: Throwable => Any): ActorBuilder[Msg, State] =
    addOnCloseFailed(Behaviors.registerFailCase(f, "onCloseFailed"))

  inline def withNoCloseFailed(): ActorBuilder[Msg, State] = copy(onCloseFailIds = Set.empty)

  /**
   * Configures the actor to use a serial dispatch queue.
   *
   * Serial dispatch ensures that messages are processed one at a time in the order they are received, with reduced overhead.
   *
   * @return A new builder configured for serial dispatch
   */
  inline def withSerialDispatch(): ActorBuilder[Msg, State] =
    copy(useSerialDispatch = true, executionContext = None)

  /**
   * Configures the actor to use a serial dispatch queue if a condition is met.
   *
   * Serial dispatch ensures that messages are processed one at a time in the order they are received, with reduced overhead.
   *
   * @param p The condition to check before configuring serial dispatch
   * @return A new builder configured for serial dispatch if the condition is true, otherwise the current builder
   */
  inline def withSerialDispatchIf(p: => Boolean): ActorBuilder[Msg, State] =
    if (p) withSerialDispatch() else this

  /**
    * Configures the actor to use a parallel dispatch queue with a specified execution context.
    *
    * Parallel dispatch allows messages to be processed concurrently, potentially improving performance but with increased overhead.
    *
    * @param ec The execution context to use for parallel dispatch
    * @return A new builder configured for parallel dispatch with the specified execution context
    */
  inline def withParallelDispatch(ec: ExecutionContext): ActorBuilder[Msg, State] =
    copy(useSerialDispatch = false, executionContext = Some(ec))

  inline def withParallelDispatchIf(p: => Boolean, ec: ExecutionContext): ActorBuilder[Msg, State] =
    if (p) withParallelDispatch(ec) else this

  inline def withParallelDispatchIf(p: => Boolean, ec: ExecutionContext, orElse: => ExecutionContext): ActorBuilder[Msg, State] =
    withParallelDispatch(if (p) ec else orElse)

  /**
   * Sets the tags of the actor.
   *
   * @param newTags The new tags
   * @return A new builder with the new tags
   */
  inline def withTags(newTags: Set[ActorTag]): ActorBuilder[Msg, State] = copy(tags = newTags)

  inline def withTagsIf(p: => Boolean, newTags: => Set[ActorTag]): ActorBuilder[Msg, State] =
    if (p) withTags(newTags) else this

  inline def withTagsIf(p: => Boolean, newTags: => Set[ActorTag], orElse: => Set[ActorTag]): ActorBuilder[Msg, State] =
    withTags(if (p) newTags else orElse)

  inline def withNoTags(): ActorBuilder[Msg, State] = withTags(Set.empty)

  inline def withNoTagsIf(p: => Boolean): ActorBuilder[Msg, State] = if (p) withNoTags() else this

  inline def addTag(tag: ActorTag): ActorBuilder[Msg, State] = copy(tags = tags + tag)

  inline def removeTag(tag: ActorTag): ActorBuilder[Msg, State] = copy(tags = tags - tag)

  /**
   * Sets the ids of the beat behaviors - total functions registered in [[Behaviors]]
   * which will run at every heartbeat of the actor.
   *
   * Only [[TBehId]] (actor-taking total functions) is accepted, matching
   * [[MutableActor.onBeat(id: TBehId)]]. Plain `() => Any` functions ([[BehId]])
   * are registered through `addOnBeatTF` or the actor's `onBeat(f)` sugar, which
   * generate the id at registration time — see the Scaladoc on
   * [[MutableActor.onBeat(id: TBehId)]] for the rationale.
   *
   * @param newBeatIds The ids of the behaviors to call at every heartbeat
   * @return A new builder with the beat behaviors
   */
  inline def addOnBeats(newBeatIds: Iterable[TBehId]): ActorBuilder[Msg, State] =
    copy(onBeatIds = onBeatIds ++ newBeatIds)

  /**
   * Registers a beat behavior: the actor-taking function is kept and adapted (with the built actor
   * as the argument) at build time, when the actor exists - only then it is registered in
   * [[Behaviors]] under a generated id and added to the actor's beat registry. The id is therefore
   * generated too late to be readable on the builder; register the function yourself in `Behaviors`
   * and use [[addOnBeats]] if you need it.
   *
   * @param tf The function to run at every heartbeat - it takes the actor.
   * @return A new builder with the beat behavior
   */
  inline def addOnBeatTF(tf: TF[Msg, State]): ActorBuilder[Msg, State] = addOnBeatTFs(List(tf))

  /**
   * Registers a collection of beat behaviors: the actor-taking functions are kept (preserving the
   * order of the collection) and adapted (with the built actor as the argument) at build time,
   * when the actor exists - only then they are registered in [[Behaviors]] under generated ids and
   * added to the actor's beat registry, with no guaranteed relative order among them. The ids are
   * therefore generated too late to be readable on the builder; register the functions yourself
   * in `Behaviors` and use [[addOnBeats]] if you need them.
   *
   * @param tfs The functions to run at every heartbeat - each takes the actor.
   * @return A new builder with the beat behaviors
   */
  inline def addOnBeatTFs(tfs: Iterable[TF[Msg, State]]): ActorBuilder[Msg, State] =
	  copy(beatFuncs = beatFuncs ++ tfs)

	inline def addOnBeatsIf(p: => Boolean, newBeatIds: Iterable[TBehId]): ActorBuilder[Msg, State] =
    if (p) addOnBeats(newBeatIds) else this

  inline def addOnBeatsIf(p: => Boolean, newBeatIds: => Iterable[TBehId], orElse: => Iterable[TBehId]): ActorBuilder[Msg, State] =
    addOnBeats(if (p) newBeatIds else orElse)

  inline def addOnBeat(beatId: TBehId): ActorBuilder[Msg, State] = addOnBeats(List(beatId))
  inline def addOnBeatIf(p: => Boolean, beatId: TBehId): ActorBuilder[Msg, State] = addOnBeatsIf(p, List(beatId))
  inline def addOnBeatIf(p: => Boolean, beatId: TBehId, orElse: => TBehId): ActorBuilder[Msg, State] =
    addOnBeatsIf(p, List(beatId), List(orElse))

  inline def withNoBeat(): ActorBuilder[Msg, State] = copy(onBeatIds = Set.empty, beatFuncs = Nil)

  inline def withNoBeatIf(p: => Boolean): ActorBuilder[Msg, State] = if (p) withNoBeat() else this

  // --- Beat failure behaviors ---

  inline def addOnBeatFailedIds(newIds: Iterable[FailId]): ActorBuilder[Msg, State] =
    copy(onBeatFailIds = onBeatFailIds ++ newIds)

  inline def addOnBeatFailed(id: FailId): ActorBuilder[Msg, State] = addOnBeatFailedIds(List(id))

  inline def addOnBeatFailedF(f: Throwable => Any): ActorBuilder[Msg, State] =
    addOnBeatFailed(Behaviors.registerFailCase(f, "onBeatFailed"))

  inline def withNoBeatFailed(): ActorBuilder[Msg, State] = copy(onBeatFailIds = Set.empty)

  inline def withParent[P](parent: Actor[P, ?]): ActorBuilder[Msg, State] =
    withParent(LocalActorRef(parent))

  inline def withParent(parent: ActorRef[?]): ActorBuilder[Msg, State] = copy(parent = Some(parent))

  inline def withParentIf(p: => Boolean, parent: => ActorRef[?]): ActorBuilder[Msg, State] =
    if (p) withParent(parent) else this

  inline def withParentIf(p: => Boolean, parent: => ActorRef[?], orElse: => ActorRef[?]): ActorBuilder[Msg, State] =
    withParent(if (p) parent else orElse)

  inline def withNoParent(): ActorBuilder[Msg, State] = copy(parent = None)

  inline def withNoParentIf(p: => Boolean): ActorBuilder[Msg, State] =
    if (p) withNoParent() else this

  inline def withSystem(system: ActorSystem[?]): ActorBuilder[Msg, State] = copy(system = Some(system))

  inline def withSystemIf(p: => Boolean, system: => ActorSystem[?]): ActorBuilder[Msg, State] =
    if (p) withSystem(system) else this

  inline def withSystemIf(p: => Boolean, system: => ActorSystem[?], orElse: => ActorSystem[?]): ActorBuilder[Msg, State] =
    withSystem(if (p) system else orElse)

  inline def withNoSystem(): ActorBuilder[Msg, State] = copy(system = None)

  inline def withNoSystemIf(p: => Boolean): ActorBuilder[Msg, State] =
    if (p) withNoSystem() else this

  /**
   * Enables on-close persistence for the actor being built. When the actor is closed,
   * a snapshot of its state is stored via the configured [[Persistence]] backend.
   * The `Serializer` instances for `Msg` and `State` are captured here and passed
   * to the actor — they are needed at shutdown time to serialize the snapshot.
   *
   * @return A new builder with on-close persistence enabled
   */
  inline def withPersistOnClose(): ActorBuilder[Msg, State] = copy(persistOnClose = true)

  inline def withPersistOnCloseIf(p: => Boolean): ActorBuilder[Msg, State] =
    if (p) withPersistOnClose() else this

  /**
   * Builds the actor. The result is a [[BaseActor]] — the only actor implementation,
   * since the `BaseActor` constructor is package-private and cannot be subclassed
   * outside the `actors` package.
   *
   * @param initialize whether to run the onInit behaviors immediately (default `true`)
   * @return the built actor
   */
  def build(initialize: Boolean = true)(using ec: ExecutionContext): BaseActor[Msg, State] = {
    if (useSerialDispatch)
      buildActor(state, initialize)(using DispatchQueue(DispatchQueue.Serial, ExecutionContext.global))
    else
      buildActor(state, initialize)(using executionContext.getOrElse(ec))
  }

  private def buildActor(state: State, initialize: Boolean)(using ExecutionContext): BaseActor[Msg, State] = {
    // The builder holds only the heartbeat id; the strategy is resolved here, at build time.
    // An id that resolves to nothing (empty, unregistered custom, malformed serialized form)
    // falls back to the default beat with a warning.
    val resolvedHeartbeat = HeartBeatStrategy.get(heartbeatId).getOrElse {
      Logger.warn(id.str, s"Heartbeat id '$heartbeatId' could not be resolved; using the default beat")
      defBeat
    }
    val actor = new BaseActor[Msg, State](id, state, resolvedHeartbeat, tags, parent, system, persistOnClose)
    // The builder's ids are unordered sets, so the behaviors configured here have no guaranteed
    // relative run order - the actor also doesn't attach them in any particular order.
	  val (validInits, invalidInits) = onInitIds.partition(Behaviors.isRegistered)
	  if (invalidInits.nonEmpty) {
		  Logger.error(id.str, s"Invalid onInit ids found when building the actor: $invalidInits")
	  }
    validInits.foreach(actor.onInit)

	  val (validInitFails, invalidInitFails) = onInitFailIds.partition(Behaviors.isRegistered)
	  if (invalidInitFails.nonEmpty) {
		  Logger.error(id.str, s"Invalid onInit fail ids found when building the actor: $invalidInitFails")
	  }
	  validInitFails.foreach(actor.onInitFailedId)

	  if (!pbehId.isEmpty) {
		  if (Behaviors.isRegistered(pbehId)) actor.setBehavior(pbehId)
		  else {
			  Logger.error(id.str, s"Invalid behavior id found when building the actor: $pbehId")
		  }
	  }

	  val (validBeats, invalidBeats) = onBeatIds.partition(Behaviors.isRegistered)
	  if (invalidBeats.nonEmpty) {
		  Logger.error(id.str, s"Invalid onBeat ids found when building the actor: $invalidBeats")
	  }
	  validBeats.foreach(actor.onBeat)
	  // the beat TFs are adapted with the built actor now - the functions close over it
	  beatFuncs.foreach(actor.onBeat)

	  val (validBeatFails, invalidBeatFails) = onBeatFailIds.partition(Behaviors.isRegistered)
	  if (invalidBeatFails.nonEmpty) {
		  Logger.error(id.str, s"Invalid onBeat fail ids found when building the actor: $invalidBeatFails")
	  }
	  validBeatFails.foreach(actor.onBeatFailedId)

    val (validPauses, invalidPauses) = onPauseIds.partition(Behaviors.isRegistered)
	  if (invalidPauses.nonEmpty) {
		  Logger.error(id.str, s"Invalid onPause ids found when building the actor: $invalidPauses")
	  }
	  validPauses.foreach(actor.onPause)

	  val (validPauseFails, invalidPauseFails) = onPauseFailIds.partition(Behaviors.isRegistered)
	  if (invalidPauseFails.nonEmpty) {
		  Logger.error(id.str, s"Invalid onPause fail ids found when building the actor: $invalidPauseFails")
	  }
	  validPauseFails.foreach(actor.onPauseFailedId)

	  val (validUnpauses, invalidUnpauses) = onUnpauseIds.partition(Behaviors.isRegistered)
	  if (invalidUnpauses.nonEmpty) {
		  Logger.error(id.str, s"Invalid onUnpause ids found when building the actor: $invalidUnpauses")
	  }
	  validUnpauses.foreach(actor.onUnpause)

	  val (validUnpauseFails, invalidUnpauseFails) = onUnpauseFailIds.partition(Behaviors.isRegistered)
	  if (invalidUnpauseFails.nonEmpty) {
		  Logger.error(id.str, s"Invalid onUnpause fail ids found when building the actor: $invalidUnpauseFails")
	  }
	  validUnpauseFails.foreach(actor.onUnpauseFailedId)

	  val (validCloses, invalidCloses) = onCloseIds.partition(Behaviors.isRegistered)
	  if (invalidCloses.nonEmpty) {
		  Logger.error(id.str, s"Invalid onClose ids found when building the actor: $invalidCloses")
	  }
	  validCloses.foreach(actor.onClose)

	  val (validCloseFails, invalidCloseFails) = onCloseFailIds.partition(Behaviors.isRegistered)
	  if (invalidCloseFails.nonEmpty) {
		  Logger.error(id.str, s"Invalid onClose fail ids found when building the actor: $invalidCloseFails")
	  }
	  validCloseFails.foreach(actor.onCloseFailedId)

	  if (initialize) actor.initialize()
    actor
  }
}

/**
 * Companion object for ActorBuilder with factory methods and pre-defined strategies.
 */
object ActorBuilder {

  /**
    * Creates a new ActorBuilder with the specified initial state.
    *
    * @tparam Msg   The actor's declared protocol (see Message types in [[Actor]]).
    * @tparam State The type of internal state
    * @return A new ActorBuilder instance
    */
  def apply[Msg : {ClassTag, Serializer}, State : {ClassTag, Serializer}](id: ActorId, state: State): ActorBuilder[Msg, State] = 
	  new ActorBuilder(id = id, state = state)
  inline def apply[Msg : {ClassTag, Serializer}, State : {ClassTag, Serializer}](state: State): ActorBuilder[Msg, State] = 
	  apply(id = ActorId(), state = state)
  inline def apply[Msg :  {ClassTag, Serializer}](): ActorBuilder[Msg, Unit] = ActorBuilder[Msg, Unit](state = ())

	def apply[Msg : {ClassTag, Serializer}, State : {ClassTag, Serializer}](state: State, spawn: SystemMsg.Spawn): ActorBuilder[Msg, State] = {
		ActorBuilder[Msg, State](spawn.actorId, state)
			.setBehaviorIf(spawn.behavior.nonEmpty, spawn.behavior)
			.withHeartbeatIf(spawn.heartbeat.nonEmpty, spawn.heartbeat.get)
			.addOnInitsIf(spawn.onInit.nonEmpty, spawn.onInit)
			.addOnBeatsIf(spawn.onBeat.nonEmpty, spawn.onBeat)
			.addOnPausesIf(spawn.onPause.nonEmpty, spawn.onPause)
			.addOnUnpausesIf(spawn.onUnpause.nonEmpty, spawn.onUnpause)
			.addOnClosesIf(spawn.onClose.nonEmpty, spawn.onClose)
			.withSerialDispatchIf(spawn.useSerialDispatch)
	}
}
