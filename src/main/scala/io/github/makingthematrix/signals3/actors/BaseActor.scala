package io.github.makingthematrix.signals3.actors

import io.github.makingthematrix.signals3.actors.Actor.*
import io.github.makingthematrix.signals3.actors.HeartBeatStrategy.*
import io.github.makingthematrix.signals3.generators.GeneratorStream
import io.github.makingthematrix.signals3.{BehId, Behaviors, Closeable, CloseableFuture, CloseableSourceStream, FailId, Initializable, Logger, PBehId, Pausable, SerialDispatchQueue, SourceStream, Stream, TBehId}
import io.github.makingthematrix.signals3.Behaviors.*
import io.github.makingthematrix.signals3.actors.LogActor.LogMsg
import io.github.makingthematrix.signals3.actors.LogActor.LogMsg.*
import io.github.makingthematrix.signals3.actors.SystemMsg.{Done, Ref, WrappedMsg}
import io.github.makingthematrix.signals3.FailId.*

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean
import scala.Conversion.into
import scala.collection.mutable
import scala.concurrent.duration.{DurationLong, FiniteDuration}
import scala.concurrent.{Await, ExecutionContext, Future, Promise}
import scala.reflect.ClassTag
import scala.util.chaining.*
import scala.util.{Failure, Success, Try}
import scala.jdk.CollectionConverters.*

/**
	* Represents an implementation of a mutable actor with a customizable state, behaviors, and heartbeat strategy.
	* Construction is package-private: create actors through [[Actor.apply]] or [[ActorBuilder]]
	* (and actor systems through [[ActorSystem]]) — direct construction is not supported outside
	* this package, among other reasons because a custom heartbeat strategy must be registered
	* in [[HeartBeatStrategy]] to survive persistence.
	*
	* @tparam Msg   The declared regular-message protocol; see Message types in [[Actor]].
	* @tparam State The type representing the internal state of the actor.
	*/
class BaseActor[Msg : {ClassTag, Serializer}, State : {ClassTag, Serializer}] private[actors] (
	override val id: ActorId,
  protected var _state: State,
  protected val heartbeat: HeartBeatStrategy = Actor.defBeat,
  override val tags: Set[ActorTag] = Set.empty,
  override val parent: Option[ActorRef[?]] = None,
  override val system: Option[ActorSystem[?]] = None,
  override val persistOnClose: Boolean = false
)(using ec: ExecutionContext)
	extends MutableActor[Msg, State] with Closeable with Pausable with Initializable {
	import AnyActorRef.*
	import ActorPath.*
	import ActorId.*

	protected type MsgEntry = (msg: Msg, rsp: Option[Promise[Msg]])
	protected type SysEntry = (msg: SystemMsg, rsp: Option[Promise[SystemMsg]])

	protected val children = new ConcurrentHashMap[ActorId, AnyActorRef]()

	// a queue of messages incoming from other actors and other sources; see the ! operator.
	// The appends happen in the per-event futures of the stream subscriptions - on any thread -
	// while the beat thread drains the queue in place, so the queue must support a concurrent
	// add and poll: a swapped-out mutable queue whose append raced the drain used to lose
	// messages silently (see LogActor.md, section 9).
	protected val msgs = new ConcurrentLinkedQueue[MsgEntry]
	// a stream that serves as a single entry for the msgs queue to prevent concurrent modification; see the "!" operator.
	protected val msgStream: SourceStream[MsgEntry] = Stream[MsgEntry]()
	// a queue of system messages incoming from the controller; see the ! operator.
	protected val sysMsgs = new ConcurrentLinkedQueue[SysEntry]
	// a stream that serves as a single entry for the sysMsgs queue to prevent concurrent modification; see the "! operator.
	protected val sysStream: SourceStream[SysEntry] = Stream[SysEntry]()
	// the id of the actor's behavior - a partial function which tries to process an
	// incoming message; the functions live in `Behaviors` and are retrieved by the id at the moment
	// a message is processed; see the processMessages method.
	private val behaviorStack = mutable.Stack[PBehId]()
	private final inline def currentBehavior: Option[PBehId] = behaviorStack.headOption

	// the "beating heart" of the actor; depending on the strategy, accumulated messages are processed at each beat or when the message appears (reactive).
	private lazy val beat = GeneratorStream.heartbeat(() => interval())
	
	override val isSerial: Boolean = ec.isInstanceOf[SerialDispatchQueue]

	// Fails the reply promises of the entries still waiting in a queue when the actor closes;
	// the messages themselves are dropped - a closed actor processes nothing anymore.
	private def failMsgEntries(): Unit = {
		var entry = msgs.poll()
		while (entry != null) {
			val (_, rsp) = entry
			rsp.foreach(_.tryFailure(actorIsClosed))
			entry = msgs.poll()
		}
	}

	private def failSysEntries(): Unit = {
		var entry = sysMsgs.poll()
		while (entry != null) {
			val (_, rsp) = entry
			rsp.foreach(_.tryFailure(actorIsClosed))
			entry = sysMsgs.poll()
		}
	}

	// a method used every consecutive beat to calculate the time for the next beat
	private def interval(): FiniteDuration = {
		inline def hasMsg: Boolean = !msgs.isEmpty || !sysMsgs.isEmpty
		heartbeat match {
			case Linear(time, _)                => time
			case Reactive(time, _, _) if hasMsg => time
			case Reactive(_, time, _)           => time
			case CustomLinear(interval, _)      => interval()
			case CustomReactive(interval, _)    => interval(hasMsg)
		}
	}

	override val in: CloseableSourceStream[Msg] = CloseableSourceStream[Msg]()
	in.map(msg => (msg, None)).pipeTo(msgStream)

	override val out: CloseableSourceStream[Msg] = CloseableSourceStream[Msg]()

	private def updateReactiveBeat(): Unit = {
		inline def update(time: FiniteDuration): Unit =
			if (time.length == 0L) beat.force() else CloseableFuture.delayed(time) { beat.force() }
		heartbeat match {
			case Reactive(time, _, _)        => update(time)
			case CustomReactive(interval, _) => update(interval(true))
			case _ =>
		}
	}

	msgStream.foreach { msg => msgs.add(msg); updateReactiveBeat() }
	sysStream.foreach { msg => sysMsgs.add(msg); updateReactiveBeat() }

	/**
		* Sets the partial behavior which handles the incoming messages.
		* The behavior - a partial function registered in [[Behaviors]] - is not stored here:
		* the actor keeps only the id, and the function is retrieved from `Behaviors` at the moment
		* a message is given to it. Setting a behavior pushes its id onto the actor's behavior stack;
		* the top of the stack is the current behavior. The previous behaviors stay on the stack -
		* they can be returned to with [[unwindBehavior]]. Setting the current behavior again is a no-op.
		*
		* @param id The id of a behavior registered in [[Behaviors]].
		*/
	override protected[actors] def setBehavior(id: PBehId): Unit = setBehavior(id, None)

	protected def setBehavior(id: PBehId, p: Option[Promise[SystemMsg]]): Unit =
		if (currentBehavior.contains(id)) respondDone(p)
		else Behaviors.getPBeh[Msg, State](id) match {
			case Some(_) =>
				behaviorStack.push(id)
				respondDone(p)
			case _ => respondInvalidId(p, id)
		}

	/**
		* Unwinds the actor's behavior stack: the current behavior is popped and the previously set
		* one becomes current again. An actor with an empty stack has no current behavior and receives
		* no message processing until a behavior is set again; unwinding an empty stack is a silent no-op.
		*/
	override protected[actors] def unwindBehavior(): Unit = unwindBehavior(None)

	protected def unwindBehavior(p: Option[Promise[SystemMsg]]): Unit = {
		if (currentBehavior.nonEmpty) behaviorStack.pop()
		respondDone(p)
	}
	
	override def ask(msg: SystemMsg, path: ActorPath): CloseableFuture[SystemMsg] = if (!isClosed) {
		inline def sendToStream() = CloseableFuture.from(Promise[SystemMsg]().tap { p => sysStream ! (msg, Some(p)) })
		path match {
			case Local(id) if id.emptyOrSame(this.id)                           => sendToStream()
			case Remote(sId, `id`) if sId.isEmpty || system.exists(_.id == sId) => sendToStream()
			case _ if system.nonEmpty                                           => system.get.ask(msg, path)
			case _ => Actor.wrongPath(path)
		}
	} else ActorIsClosed[SystemMsg]

	override def ask(msg: into[Msg], path: ActorPath): CloseableFuture[Msg] = if (!isClosed) {
		inline def sendToStream() = CloseableFuture.from(Promise[Msg]().tap { p => msgStream ! (msg, Some(p)) })
		path match {
			case Local(id) if id.emptyOrSame(this.id)                           => sendToStream()
			case Remote(sId, `id`) if sId.isEmpty || system.exists(_.id == sId) => sendToStream()
			case _ if system.nonEmpty                                           => system.get.typed[Msg] match {
				case Some(typed) => typed.ask(msg, path)
				case None        => system.get.inquire(msg, path)
			}
			case _ => Actor.wrongPath(path)
		}
	} else ActorIsClosed[Msg]

	override def tell(msg: SystemMsg, path: ActorPath): Unit = if (!isClosed) path match {
		case Local(id) if id.emptyOrSame(this.id)                           => sysStream ! (msg, None)
		case Remote(sId, `id`) if sId.isEmpty || system.exists(_.id == sId) => sysStream ! (msg, None)
		case _ if system.nonEmpty                                           => system.get.tell(msg, path)
		// kept direct: this case implies an empty system, so the guards of `log` always fail and the
		// log route can never serve it - the same reasoning as `respondActorIsClosed`
		case _ => Logger.error(id.str, s"ActorImpl.tell, wrong path for system message $msg: $path")
	}

	override def tell(msg: into[Msg], path: ActorPath): Unit = if (!isClosed) {
		import ActorPath.*
		path match {
			case Local(id) if id.emptyOrSame(this.id)                           => msgStream ! (msg, None)
			case Remote(sId, `id`) if sId.isEmpty || system.exists(_.id == sId) => msgStream ! (msg, None)
			case _ if system.nonEmpty                                           => system.get.typed[Msg] match {
				case Some(typed) => typed.tell(msg, path)
				case None        => system.get.inform(msg, path)
			}
			// kept direct, as in the system message tell above
			case _ => Logger.error(id.str, s"ActorImpl.tell, wrong path: $path")
		}
	}

	private val isProcessing = AtomicBoolean(false)

	// Processes awaiting messages and system messages
	// Should NOT be called directly - always only through `inStream` or wrapped in a future.
	private def processMessages(): Unit = {
		def process(): Unit = {
			processSystemMessages()
			if (!isClosed && !isPaused) processRegularMessages()
		}

		if (!isProcessing.getAndSet(true)) {
			if (isSerial) { process(); isProcessing.set(false) }
			else Future(process()).onComplete(_ => isProcessing.set(false))
		}
	}

	final protected def respond(pOpt: Option[Promise[SystemMsg]], rsp: SystemMsg): Unit = {
		pOpt.foreach(p => Try(p.tryComplete(Success(rsp))))
	}

	final protected def respond(pOpt: Option[Promise[SystemMsg]], rsp: Future[SystemMsg]): Unit = {
		pOpt.foreach(_.completeWith(rsp))
	}

	inline final protected def respond(pOpt: Option[Promise[SystemMsg]], rsp: CloseableFuture[SystemMsg]): Unit =
		respond(pOpt, rsp.future)
		
	inline final protected def respondDone(pOpt: Option[Promise[SystemMsg]]): Unit = respond(pOpt, Done)
	
	final protected def respondInvalidId(pOpt: Option[Promise[SystemMsg]], id: ActorId | BehId | TBehId | PBehId | FailId): Unit = {
		respond(pOpt, invalidId(id)); if (pOpt.isEmpty) logError(s"Invalid ID: $id.", tryFallback = true)
	}

	final protected def respondInvalidState[S](pOpt: Option[Promise[SystemMsg]], id: ActorId, state: Option[S]): Unit = {
		respond(pOpt, invalidState(id, state)); if (pOpt.isEmpty) logError(s"Invalid state: $id, $state", tryFallback = true)
	}

	final protected def respondUnhandledMsg(pOpt: Option[Promise[SystemMsg]], error: String): Unit = {
		respond(pOpt, unhandledMsg(error)); if (pOpt.isEmpty) logError(s"Unhandled msg: $error", tryFallback = true)
	}

	final protected def respondActorIsClosed(pOpt: Option[Promise[SystemMsg]]): Unit = {
		respond(pOpt, ActorIsClosed[SystemMsg]); if (pOpt.isEmpty) Logger.error(id.str, "Actor is closed.")
	}

	final protected def respondActorIsInit(pOpt: Option[Promise[SystemMsg]]): Unit = {
		respond(pOpt, ActorIsInit[SystemMsg]);  if (pOpt.isEmpty) logError(s"Actor is already initialized: $id.", tryFallback = true)
	}

	final protected def respondNoRefFoundForTags(pOpt: Option[Promise[SystemMsg]], tags: Set[ActorTag]): Unit = {
		respond(pOpt, noRefFound(tags)); if (pOpt.isEmpty) logError(s"No valid actor ref found for tags: $tags.", tryFallback = true)
	}

	private def registerAsChild[M](ref: ActorRef[M], p: Option[Promise[SystemMsg]])(using msgTag: ClassTag[M]): Unit = {
		val entry = (ref, msgTag)
		if (children.putIfAbsent(entry.id, entry) == null) respond(p, entry.toRef)
		else respondInvalidId(p, entry.id)
	}

	private def askForChild(childId: ActorId, p: Option[Promise[SystemMsg]])(using requested: ClassTag[?]): Unit =
		Option(children.get(childId)) match {
			case None => respondInvalidId(p, childId) // TODO: implement nested search
			case Some(entry) if entry.msgTag == requested => respond(p, entry.toRef)
			case Some(entry) => respondUnhandledMsg(p, s"Child '$childId' has message type ${entry.msgTag}; requested $requested")
		}

	override def getChild[M : ClassTag](childId: ActorId): Option[ActorRef[M]] =
		Option(children.get(childId)).flatMap(_.as[M])

	protected def logFallback(msg: LogMsg): Unit = {
		msg match {
			case Trace(id, msg, ts) => Logger.trace(id.str, msg, ts)
			case Debug(id, msg, ts) => Logger.debug(id.str, msg, ts)
			case Info(id, msg, ts) => Logger.info(id.str, msg, ts)
			case Warn(id, msg, ts) => Logger.warn(id.str, msg, ts)
			case Error(id, msg, None, ts) => Logger.error(id.str, msg, ts)
			case Error(id, msg, Some(error), ts) => Logger.error(id.str, msg, error, ts)
			case _ =>
		}
	}
		
	override protected[actors] def log(msg: LogMsg, tryFallback: Boolean): Unit = {
		val res = if (!isInitialized || isClosed || system.isEmpty) false else {
			system.foreach {_ ! WrappedMsg(msg, tags = Set(ActorTag.Log))}
			true
		}
		if (!res && tryFallback) logFallback(msg)
	}
	
	// Processes system messages; should NOT be called directly - always from `processMessages`.
	// The queue is drained in place until empty: entries which arrive while the drain runs
	// (e.g. a requeue) can be picked up by the same drain, everything else waits for the next beat.
	private def processSystemMessages(): Unit = {
		var entry = sysMsgs.poll()
		while (entry != null) {
			processSysEntry(entry)
			entry = sysMsgs.poll()
		}
	}

	import SystemMsg.*

	protected def unwrap(w: WrappedMsg[?], p: Option[Promise[SystemMsg]])(using msgTag: ClassTag[Msg]): Unit =
		if (w.msgTag != msgTag) respondUnhandledMsg(p, mismatch(id, msgTag, w.msg))
		else {
			val reply = p.map { outerP =>
				Promise[Msg]().tap { innerP =>
					outerP.completeWith(innerP.future.map(SystemMsg.wrap[Msg](_)))
				}
			}
			msgs.add((w.msg.asInstanceOf[Msg], reply))
		}

	protected def processSysEntry(msg: SysEntry): Unit = msg match {
		case (Pause, p)                   => pause(); respondDone(p)
		case (Unpause, p)                 => unpause(); respondDone(p)
		case (Close, p)                   => if (p.isEmpty) close() else respond(p, shutdown().map(_ => Done))
		case (SetBehavior(pbehId), p)     => setBehavior(pbehId, p)
		case (UnwindBehavior, p)          => unwindBehavior(p)
		case (data: Spawn, p)             => spawn(data, p)
		case (ActorClosed(id), p)         => removeChild(id, p)
		case (Unregister(id), p)          => removeChild(id, p)
		case (AddOnBeat(tbehId), p)       => addOnBeat(tbehId, p)
		case (AddOnInit(behId), p)        => addOnInit(behId, p)
		case (AddOnPause(behId), p)       => addOnPause(behId, p)
		case (AddOnUnpause(behId), p)     => addOnUnpause(behId, p)
		case (AddOnClose(behId), p)       => addOnClose(behId, p)
		case (RemoveOnBeat(tbehId), p)    => removeOnBeat(tbehId); respondDone(p)
		case (RemoveOnInit(behId), p)     => removeOnInit(behId); respondDone(p)
		case (RemoveOnPause(behId), p)    => removeOnPause(behId); respondDone(p)
		case (RemoveOnUnpause(behId), p)  => removeOnUnpause(behId); respondDone(p)
		case (RemoveOnClose(behId), p)    => removeOnClose(behId); respondDone(p)
		case (ResetOnBeat, p)             => resetOnBeat(); respondDone(p)
		case (ResetOnInit, p)             => resetOnInit(); respondDone(p)
		case (ResetOnPause, p)            => resetOnPause(); respondDone(p)
		case (ResetOnUnpause, p)          => resetOnUnpause(); respondDone(p)
		case (ResetOnClose, p)            => resetOnClose(); respondDone(p)
		case (reg: RegisterAsChild[?], p) => registerAsChild(reg.ref, p)(using reg.msgTag)
		case (ask: AskForChild[?], p)     => askForChild(ask.actorId, p)(using ask.msgTag)
		case (w: WrappedMsg[?], p)        => unwrap(w, p)
		case (other, p)                   => respondUnhandledMsg(p, other.toString)
	}

	private def addOnBeat(tbehId: TBehId, p: Option[Promise[SystemMsg]]): Unit = {
		if (isClosed) respondActorIsClosed(p)
		else if (onBeat(tbehId)) respondDone(p)
		else respondInvalidId(p, tbehId)
	}

	private def addOnInit(behId: BehId | TBehId, p: Option[Promise[SystemMsg]]): Unit = {
		if (isInitialized) respondActorIsInit(p)
		else if (onInit(behId)) respondDone(p)
		else respondInvalidId(p, behId)
	}

	private def addOnPause(behId: BehId | TBehId, p: Option[Promise[SystemMsg]]): Unit = {
		if (isClosed) respondActorIsClosed(p)
		else if (onPause(behId)) respondDone(p)
		else respondInvalidId(p, behId)
	}

	private def addOnUnpause(behId: BehId | TBehId, p: Option[Promise[SystemMsg]]): Unit = {
		if (isClosed) respondActorIsClosed(p)
		else if (onUnpause(behId)) respondDone(p)
		else respondInvalidId(p, behId)
	}

	private def addOnClose(behId: BehId | TBehId, p: Option[Promise[SystemMsg]]): Unit = {
		if (isClosed) respondActorIsClosed(p)
		else if (onClose(behId)) respondDone(p)
		else respondInvalidId(p, behId)
	}

	private def processMsgEntry(entry: MsgEntry)(using onMessage: PF[Msg, State]): Unit = {
		val (msg, pOpt) = entry
		val res = Try {
			if (isSerial) onMessage(msg, this)
			else Await.result(Future { onMessage(msg, this) }, heartbeat.timeout)
		}
		pOpt.foreach(p =>
			res match {
				case Success(Some(rsp)) => p.tryComplete(Try(rsp))
				case Success(None)      => p.tryComplete(FailToRespond[Msg])
				case Failure(t)         => p.tryComplete(Failure(t))
			}
		)
	}
	
	protected def removeChild(id: ActorId, p: Option[Promise[SystemMsg]] = None): Unit =
		if (children.containsKey(id)) {
			children.remove(id)
			respondDone(p)
		} else respondInvalidId(p, id)

	protected def spawn(data: SystemMsg.Spawn, p: Option[Promise[SystemMsg]]): Unit = {
		if (children.containsKey(data.actorId)) respondInvalidId(p, data.actorId) else {
			val b1 = ActorBuilder[Msg, State](this.state)
				.withIdIf(data.actorId.nonEmpty, data.actorId)
				.withHeartbeat(data.heartbeat.getOrElse(this.heartbeat))
				.withTags(tags + ActorTag.Child)
				.withParent(this)
				.withSystemIf(system.nonEmpty, system.get)
				.addOnInits(data.onInit)
				.addOnBeats(data.onBeat)
				.addOnPauses(data.onPause)
				.addOnUnpauses(data.onUnpause)
				.addOnCloses(data.onClose)
			val b2 = data.executionContext.fold(b1)(b1.withParallelDispatch)
			val b3 = if (data.useSerialDispatch) b2.withSerialDispatch() else b2
			val b4 = {
				if (data.behavior.nonEmpty && Behaviors.isRegistered(data.behavior)) b3.setBehavior(data.behavior)
				else if (currentBehavior.nonEmpty && Behaviors.isRegistered(currentBehavior.get)) b3.setBehavior(currentBehavior.get)
				else b3
			}
			val child = LocalActorRef(b4.build(data.initialize))
			children.put(child.id, AnyActorRef(child))
			respond(p, Ref(child))
		}
	}

	// Processes regular messages; should NOT be called directly - always from `processMessages`
	// Note: A message may result in altering the behavior stack, but the new current behavior will be used only in the next processing.
	// This is actually consistent with sending a system message for altering the behavior stack, as system messages are
	// processed before regular ones, so at the beginning of the next processing the stack will be changed and its new top
	// will be used for that processing of regular messages.
	// Every message is handled by the current behavior - the top of the behavior stack. An actor with
	// no current behavior - empty stack, or an id no longer registered in Behaviors - is dormant: its
	// incoming messages stay in the queue until a behavior is available to process them.
	private def processRegularMessages(): Unit =
		currentBehavior.foreach { pbehId =>
			val pf = Behaviors.getPBeh[Msg, State](pbehId).map(_.pf)
			if (pf.isEmpty) {
				logWarn(s"The partial behavior $pbehId was unregistered but not removed from the registry stack of the actor $id.", tryFallback = true)
				unwindBehavior()
			} else pf.foreach { onMessage =>
				// An entry is polled only when the guards pass, so a pause or a close mid-drain
				// leaves the remaining entries in the queue - a paused actor keeps its messages.
				var go = true
				while (go && !isPaused && !isClosed) {
					val entry = msgs.poll()
					go = entry != null
					if (go) processMsgEntry(entry)(using onMessage)
				}
			}
		}

	onInit { () => 
		beat.foreach { _ =>
			processMessages()
			if (!isPaused) runOnBeat()
		}
		system.foreach(_.tell(Register(LocalActorRef(this), tags)))
	}

	onInitFailed { t =>
		logError(s"Failed to initialize actor $id: ${t.getMessage}", t, tryFallback = true)
		close()
	}

	onCloseFailed { t =>  logError(s"Failed to close actor $id: ${t.getMessage}", t, tryFallback = true) }
	
	/*
	`onInitFailed` and `onCloseFailed` are so-called "one shots". They are not persisted and are expected to be recreated,
	 if necessary. On contrary,`onPauseFailed` can be called many times and should survive persistence-recovery. For that,
	 it needs to be registered in `Behaviors` under a stable `FailId`.
	 */
	Behaviors.registerFail(
		s"fail-onpause-for-$id".fail -> { t => logError(s"Failed to pause actor $id: ${t.getMessage}", t, tryFallback = true) },
	)
	onPauseFailedId(s"fail-onpause-for-$id".fail)

	override def initialize(): Boolean = if (!initialized.getAndSet(true)) {
		if (runOnInit(this)) { logDebug(s"The actor $id initialized"); true } else {
			initialized.set(false)
			false
		}
	} else false

	override def pause(): Boolean =
		if (!isClosed && !paused.getAndSet(true)) {
			if (runOnPause(this)) { logDebug(s"The actor $id paused"); true }
			else {
				paused.set(false)
				false
			}
		}
		else false

	override def unpause(): Boolean =
		if (!isClosed && paused.getAndSet(false)) {
			if (runOnUnpause(this)) { logDebug(s"The actor $id unpaused"); true }
			else {
				paused.set(true)
				false
			}
		}
		else false


	/**
		* Closes the actor and performs necessary checks to ensure all messages are completed before finalizing the closure.
		*
		* The actor's own `onClose` behaviors run first (through `closeAndCheck` of `CanBeClosed`). If any of them throws,
		* the close is aborted: `closeAndCheck` returns `false`, the actor stays open, closed is rolled back, and the
		* failure is reported to the `onCloseFailed` behaviors. The close can then be retried.
		*
		* If the user behaviors succeed, this method closes the heartbeat, processes any pending messages,
		* closes the `in`/`out` streams and the children, notifies the parent and the system, and returns
		* a future which succeeds when the heartbeat is closed.
		*
		* @return `true` if the actor and its heartbeat are successfully closed, `false` otherwise.
		*/
	override def closeAndCheck(): Boolean = Try(Await.ready(shutdown(), heartbeat.timeout + 5.seconds)).isSuccess

	// Persists a snapshot of this actor via the configured backend. Called from `shutdown()`
	// when `persistOnClose` is set — after `runOnClose` succeeds but before the message queues
	// are drained and the lifecycle registries wiped, so the snapshot captures the pre-shutdown
	// state. A failure is logged and does not prevent the shutdown.
	private def persistSnapshot(): Unit = 
		Persistence.persist(this) match {
			case Success(_) => logDebug(s"Actor $id persisted on close")
			case Failure(t) => logError(s"Failed to persist actor $id on close: ${t.getMessage}", t, tryFallback = true)
		}
	
	protected def shutdown(): Future[SystemMsg] = {
		if (closed.getAndSet(true)) Future.failed(CloseFailedException(id))
		else if (!runOnClose(this)) {
			closed.set(false)
			Future.failed(CloseFailedException(id))
		} else {
			if (persistOnClose) persistSnapshot()
			children.values.asScala.foreach(child => child.ref ! SystemMsg.Close)
			in.close()
			out.close()
			beat.closeAndCheck()
			failMsgEntries()
			failSysEntries()
			parent.foreach(_ ! ActorClosed(id))
			system.foreach(_ ! ActorClosed(id))
			resetOnInit()
			resetOnPause()
			resetOnUnpause()
			resetOnBeat()
			resetOnClose()
			beat.isClosedSignal.onTrue.map(_ => ActorClosed(id))
		}
	}

	override def state: State = _state

	override def state_=(newState: State): Unit = { _state = newState }

	/** Looks up an actor ref in this actor's system by id and declared protocol.
	  * Returns `None` if the actor has no system, the id is unknown, or the protocol doesn't match. */
	override def getRef[M : ClassTag](actorId: ActorId): Option[ActorRef[M]] = system.flatMap(_.getRef[M](actorId))

	override def getRef[M: ClassTag](tags: Set[ActorTag]): Option[ActorRef[M]] = system.flatMap(_.getRef[M](tags))

	override def getRefs[M: ClassTag](tags: Set[ActorTag]): Set[ActorRef[M]] = system match {
		case Some(sys) => sys.getRefs(tags)
		case None => Set.empty
	}

	// --- Persistence support (Phase 2) ---

	// The behavior stack ids, top-first (the head is the current behavior).
	private inline def behaviorStackIds: List[PBehId] = behaviorStack.toList

	// The pending regular messages, without their reply promises.
	// Weakly consistent snapshot: may miss a message arriving concurrently.
	private inline def pendingMessages: List[Msg] = msgs.asScala.toList.map(_.msg)

	// Adds new messages directly to the queue, bypassing msgStream.
	// Usually called by Persistence.recover after the actor is built but before initialize(),
	// so messages are waiting when the actor starts. No reply promises attached.
	private[actors] def enqueue(newMsgs: Iterable[Msg]): Unit = {
		import scala.jdk.CollectionConverters.IterableHasAsJava
		msgs.addAll(newMsgs.map(_ -> None).asJavaCollection)
	}

	// A serializable snapshot of this actor's state, for persistence.
	// All mutable state is copied first, then serialized — a serializer throwing
	// is caught by the Try and returned as a Failure.
	//
	// The actor is paused around the snapshot and unpaused after, so the captured fields
	// describe the same point in time: once paused, the beat thread polls no new messages
	// (processRegularMessages checks isPaused before each poll), which closes the
	// torn-snapshot race between `state` and `messages`. The pause is skipped when the
	// actor is already paused — that pause belongs to someone else and is not lifted
	// here — or closed, where message processing has already stopped. A failed pause is
	// logged and the snapshot is taken anyway (best effort). A message already in flight
	// when the pause lands can still be processed mid-snapshot; waiting for it would
	// deadlock when persist is called from inside a behavior.
	override def toActorData: Try[ActorData] = {
		val pauseSkipped = isClosed || isPaused
		val pausedHere = !pauseSkipped && pause()
		if (!pauseSkipped && !pausedHere && !isPaused) logWarn(s"Could not pause actor $id before persisting — the snapshot may be inconsistent", tryFallback = true)

		val data = Try {
			val ss = summon[Serializer[State]]
			val sm = summon[Serializer[Msg]]
			ActorData(
				id = id,
				state = ss.serialize(_state),
				behaviorStack = behaviorStackIds, // Persisted top-first; deserialization must reverse the list to push bottom-first and recreate the stack in the original order.
				onInit = onInitIds,
				onInitFailed = onInitFailIds,
				onPause = onPauseIds,
				onPauseFailed = onPauseFailIds,
				onUnpause = onUnpauseIds,
				onUnpauseFailed = onUnpauseFailIds,
				onClose = onCloseIds,
				onCloseFailed = onCloseFailIds,
				onBeat = onBeatIds,
				onBeatFailed = onBeatFailIds,
				heartbeatId = heartbeat.toId,
				children = children.keySet().asScala.toSet,
				parent = parent.map(_.id).getOrElse("".act),
				system = system.map(_.id).getOrElse("".act),
				tags = tags.map(_.name),
				messages = pendingMessages.map(sm.serialize)
			)
		}

		if (pausedHere) {
			if (!unpause() && isPaused) logError(s"Could not unpause actor $id after persisting — the actor remains paused", tryFallback = true)
		}
		
		data
	}
}

