package io.github.makingthematrix.signals3.actors

import io.github.makingthematrix.signals3.CloseableFuture
import io.github.makingthematrix.signals3.actors.Actor.*
import io.github.makingthematrix.signals3.actors.LogActor.LogMsg

import java.util.concurrent.ConcurrentHashMap
import scala.Conversion.into
import scala.concurrent.{ExecutionContext, Future, Promise}
import scala.jdk.CollectionConverters.*
import scala.reflect.{ClassTag, TypeTest}
import scala.util.chaining.scalaUtilChainingOps
import scala.util.{Failure, Success, Try}

/** Registers actors by id and discovery tags and routes messages by path. Registered actors may
  * have different protocols. Use `inform` or `inquire` for a destination with another protocol.
  * @tparam Msg the protocol of the system's ordinary typed routes, not of every registered actor;
  *             see Message types in [[Actor]]. */
class ActorSystem[Msg : {ClassTag, Serializer}] private(
  override val id: ActorId,
  override protected val heartbeat: HeartBeatStrategy,
  override val tags: Set[ActorTag]
)(using ec: ExecutionContext)
	extends BaseActor[Msg, Unit](id, (), heartbeat, tags) { self =>
	import ActorId.*
	import ActorPath.*
	import AnyActorRef.*
	import SystemMsg.*

	// The registries of this system's actors and of the other systems registered with it.
	// ConcurrentHashMaps: the maps are mutated only by this system's own thread (its system message
	// processing), but read - when routing `tell`/`ask` - from the arbitrary threads of the senders.
	private val actorRefs  = new ConcurrentHashMap[ActorId, (entry: AnyActorRef, tags: Set[ActorTag])]()
	private val systems    = new ConcurrentHashMap[ActorId, (RemoteSystem[Msg], Set[ActorTag])]()

	// The thread-safe single lookups used by the routing below. A concurrent unregistration can make
	// the entry disappear between a `contains` check and a `get` - one lookup with an Option closes that.
	private inline def actorRef(actorId: ActorId): Option[AnyActorRef] = Option(actorRefs.get(actorId)).map(_.entry)
	private[actors] def registrationTags(actorId: ActorId): Option[Set[ActorTag]] =
		Option(actorRefs.get(actorId)).map { case (_, registeredTags) => registeredTags }
	private inline def actorRef(tags: Set[ActorTag]): Option[AnyActorRef] =
		actorRefs.asScala.values.collectFirst { case (entry, registered) if tags.subsetOf(registered) => entry }
	private inline def actorRefs(tags: Set[ActorTag]): Set[AnyActorRef] =
		actorRefs.asScala.values.collect { case (entry, registered) if tags.subsetOf(registered) => entry }.toSet
	private inline def remoteSystem(sysId: ActorId): Option[RemoteSystem[Msg]] = {
		val tuple = systems.get(sysId)
		if (tuple == null) None else Some(tuple._1)
	}

	override def getRef[M : ClassTag](actorId: ActorId): Option[ActorRef[M]] = actorRef(actorId).flatMap(_.as[M])
	override def getRef[M : ClassTag](tags: Set[ActorTag]): Option[ActorRef[M]] = actorRef(tags).flatMap(_.as[M])
	override def getRefs[M : ClassTag](tags: Set[ActorTag]): Set[ActorRef[M]] = actorRefs(tags).flatMap(_.as[M])

	private def register(system: RemoteSystem[Msg], tags: Set[ActorTag], p: Option[Promise[SystemMsg]]): Unit =
		if (!systems.containsKey(system.id)) {
			systems.put(system.id, (system, tags))
			respondDone(p)
		} else respondInvalidId(p, system.id)

	// An explicit child registration can upgrade the same actor's self-registration, adding tags and a child link.
	private def register(entry: AnyActorRef, tags: Set[ActorTag], asChild: Boolean, p: Option[Promise[SystemMsg]]): Unit =
		Option(actorRefs.get(entry.id)) match {
			case Some((owner, oldTags)) if asChild && !children.containsKey(entry.id) && owner.msgTag == entry.msgTag &&
				(owner.ref.registrationIdentity == entry.ref.registrationIdentity) =>
				actorRefs.replace(owner.id, (owner, oldTags ++ tags))
				children.put(owner.id, owner)
				respond(p, owner.toRef)
			case Some(_) => respondInvalidId(p, entry.id)
			case None =>
				actorRefs.put(entry.id, (entry, tags))
				if (asChild) children.put(entry.id, entry)
				logDebug(s"The actor ${entry.id} was registered in the system $id with tags $tags")
				respond(p, entry.toRef)
		}

	private def unregisterSystem(sysId: ActorId, p: Option[Promise[SystemMsg]]): Unit =
		if (systems.containsKey(sysId)) {
      systems.remove(sysId)
      respondDone(p)
    } else respondInvalidId(p, sysId)

	override protected def removeChild(actorId: ActorId, p: Option[Promise[SystemMsg]]): Unit = {
		if (actorRefs.containsKey(actorId)) {
			actorRefs.remove(actorId)
			logDebug(s"The actor $actorId was removed from the system $id")
			if (children.containsKey(actorId)) super.removeChild(actorId, p) else respondDone(p)
		} else respondInvalidId(p, actorId)
	}

	// Only peer-system registration still trusts the erased protocol of the RemoteSystem.
	private given RegisterSystemT: TypeTest[SystemMsg, RegisterSystem[Msg]] = trusted[SystemMsg, RegisterSystem[Msg]]

	override protected def processSysEntry(msg: SysEntry): Unit = msg match {
		case (SystemClosed(sysId), p)     => unregisterSystem(sysId, p)
		case (UnregisterSystem(sysId), p) => unregisterSystem(sysId, p)
		case (RegisterSystemT(reg), p)    => register(reg.system, reg.tags, p)
		case (reg: Register[?], p)        => register((reg.ref, reg.msgTag), reg.tags, reg.asChild, p)
		case (reg: RegisterAsChild[?], p) => register(AnyActorRef(reg), reg.tags, true, p)
		case (AskForRef(actorId, sysId, _), p) if sysId.emptyOrSame(this.id) && actorId.nonEmpty =>
			actorRef(actorId) match {
				case Some(entry) => respond(p, entry.toRef)
				case None      => respondInvalidId(p, actorId)
			}
		case (AskForRef(ActorId.Empty, sysId, tags), p) if sysId.emptyOrSame(this.id) && tags.nonEmpty =>
			actorRef(tags) match {
				case Some(entry) => respond(p, entry.toRef)
				case None        => respondNoRefFoundForTags(p, tags)
			}
		case (AskForRef(actorId, sysId, _), p) if !sysId.emptyOrSame(this.id) =>
			remoteSystem(sysId) match {
				case None         => respondInvalidId(p, sysId)
				case Some(system) => respond(p, system.ask(AskForRef(actorId)).flatMap {
					case Ref(ref) => CloseableFuture.successful(Ref(RemoteActorRef(ActorPath.Remote(sysId, actorId), toRemote)))
					case _        => invalidId(actorId) // Handle unexpected responses
				})
			}
		case (AskForSystem(sysId, tags), p) if (sysId.isEmpty && tags.isEmpty) || sysId == id =>
			respond(p, Ref(LocalActorRef(this)))
		case (AskForSystem(sysId, tags), p) if sysId.nonEmpty =>
			remoteSystem(sysId) match {
				case Some(ref) => respond(p, Ref(RemoteActorRef(ActorPath.Remote(sysId, sysId), ref)))
				case None      => respondInvalidId(p, sysId)
			}
		case (AskForSystem(ActorId.Empty, tags), p) if tags.nonEmpty =>
			systems.asScala.values.collectFirst { case (ref, ts) if tags.subsetOf(ts) => ref } match {
				case Some(ref) => respond(p, Ref(RemoteActorRef(ActorPath.Remote(ref.id, ref.id), ref)))
				case None      => respondNoRefFoundForTags(p, tags)
			}
		case (AskForRefAsync(sender, actorId, sysId, _), p) if sysId.emptyOrSame(this.id) && actorId.nonEmpty =>
			actorRef(actorId) match {
				case Some(entry) =>
					sender ! entry.toRef
					respondDone(p)
				case None =>
					// Don't send InvalidId to sender - just fail the promise consistently
					respondInvalidId(p, actorId)
			}
		case (AskForRefAsync(sender, ActorId.Empty, sysId, tags), p) if sysId.emptyOrSame(this.id) && tags.nonEmpty =>
			actorRef(tags) match {
				case Some(entry) => sender ! entry.toRef; respondDone(p)
				case None        => respondNoRefFoundForTags(p, tags)
			}
		case (AskForRefAsync(sender, actorId, sysId, _), p) if !sysId.emptyOrSame(this.id) =>
			remoteSystem(sysId) match {
			case None =>
				respond(p, invalidId(sysId))
			case Some(system) =>
				system.ask(AskForRef(actorId)).onComplete {
					case Success(Ref(ref)) =>
						sender ! Ref(RemoteActorRef(ActorPath.Remote(sysId, actorId), toRemote))
						respondDone(p)
					case Success(msg)                         => respondUnhandledMsg(p, msg.toString) // the only successful response should be RemoteSystemMsg.Ref
					case Failure(_: Actor.InvalidIdException) => respond(p, invalidId(actorId))
					case Failure(t)                           => p.foreach(_.failure(t))
				}
			}
		case (AskForSystemAsync(sender, sysId, tags), p) if (sysId.isEmpty && tags.isEmpty) || sysId == id =>
			sender ! Ref(LocalActorRef(this))
			respondDone(p)
		case (AskForSystemAsync(sender, sysId, tags), p) if sysId.nonEmpty =>
			remoteSystem(sysId) match {
				case Some(ref) =>
					sender ! Ref(RemoteActorRef(ActorPath.Remote(sysId, sysId), ref))
					respondDone(p)
				case None      => respondInvalidId(p, sysId)
			}
		case (AskForSystemAsync(sender, ActorId.Empty, tags), p) if tags.nonEmpty =>
			systems.asScala.values.collectFirst { case (ref, ts) if tags.subsetOf(ts) => ref } match {
				case Some(ref) =>
					sender ! Ref(RemoteActorRef(ActorPath.Remote(ref.id, ref.id), ref))
					respondDone(p)
				case None => respondNoRefFoundForTags(p, tags)
			}
		case (rq: Requeue[m], p) => requeue[m](rq, p)
		case (rq: SysRequeue, p) =>
			actorRef(rq.actorId) match {
				case Some(entry)              => entry.ref ! rq.msg
				case None if rq.tryNumber < 2 =>
				logDebug(s"The actor ${rq.actorId} is not registered in the system $id yet; the system message ${rq.msg} was requeued (try ${rq.tryNumber + 1})")
				this ! SysRequeue(rq.actorId, rq.msg, rq.tryNumber + 1) // requeue
				case None                     => respondInvalidId(p, rq.actorId)
			}
		case _ => super.processSysEntry(msg)
	}

	override protected[actors] def log(msg: LogMsg, tryFallback: Boolean): Unit = {
		val res = if (!isInitialized || isClosed) false else {
			val ref = actorRefs(Set(ActorTag.Log)).flatMap(_.as[LogMsg])
			if (ref.isEmpty) false else {
				ref.foreach(_ ! msg)
				true
			}
		}
		if (!res && tryFallback) logFallback(msg)
	}

	override protected def unwrap(w: WrappedMsg[?], p: Option[Promise[SystemMsg]])(using msgTag: ClassTag[Msg]): Unit = {
		if (w.tags.nonEmpty) {
			val refs = actorRefs(w.tags).collect { case (ref, mTag) if mTag == w.msgTag => ref }
			if (refs.nonEmpty) refs.foreach(_ ! w)
			// a log message with no receiver is silently ignored: no log actor in the system is a deliberate decision
			else if (w.tags != Set(ActorTag.Log)) respondUnhandledMsg(p, s"Unable to find a receiver for $w")
		}
		else if (w.msgTag != msgTag) respondUnhandledMsg(p, mismatch(id, msgTag, w.msg))
		else {
			val reply = p.map { outerP =>
				Promise[Msg]().tap { innerP => outerP.completeWith(innerP.future.map(SystemMsg.wrap[Msg](_))) }
			}
			msgs.add((w.msg.asInstanceOf[Msg], reply))
		}
	}

	private def requeue[M](rq: Requeue[M], p: Option[Promise[SystemMsg]]): Unit =
		actorRef(rq.actorId) match {
			case Some(entry) => entry.as[M](using rq.msgTag) match {
				case Some(ref) => ref.tell(rq.msg); respondDone(p)
				case None      => respondUnhandledMsg(p, mismatch(entry.id, entry.msgTag, rq.msg))
			}
			case None if rq.tryNumber < 2 =>
				logDebug(s"The actor ${rq.actorId} is not registered in the system $id yet; the message ${rq.msg} was requeued (try ${rq.tryNumber + 1})")
				sysStream ! (Requeue[M](rq.actorId, rq.msg, rq.tryNumber + 1)(using rq.msgTag), p)
			case None => respondInvalidId(p, rq.actorId)
		}

	override protected def spawn(data: Spawn, p: Option[Promise[SystemMsg]]): Unit =
		if (children.containsKey(data.actorId))
			respondInvalidId(p, data.actorId)
		else
			respondInvalidState(p, id, Some("a system can't spawn children - create the child with an explicit state and register it with RegisterAsChild"))


	/** A typed route only when the caller and this system declare the same protocol. */
	private[actors] def typed[M](using tag: ClassTag[M]): Option[ActorSystem[M]] =
		if (tag == summon[ClassTag[Msg]]) Some(this.asInstanceOf[ActorSystem[M]]) else None
		
	override def tell(msg: SystemMsg, path: ActorPath): Unit = if (!isClosed) path match {
		case Local(id)              if id.emptyOrSame(this.id)    => sysStream ! (msg, None)
		case Remote(sysId, `id`)    if sysId.emptyOrSame(this.id) => sysStream ! (msg, None)
		case Local(actorId)                                       => tellLocal(actorId, msg)
		case Remote(sysId, actorId) if sysId.emptyOrSame(this.id) => tellLocal(actorId, msg)
		case Remote(sysId, _)       if sysId != id                => remoteSystem(sysId) match {
			case Some(ref) => ref.tell(msg, path)
			case None      => logError(s"ActorSystem.tell, invalid system or actor id: $path", tryFallback = true)
		}
		case _ => logError(s"ActorSystem.tell, invalid system or actor id: $path", tryFallback = true)
	}

	private def tellLocal(actorId: ActorId, msg: SystemMsg): Unit = actorRef(actorId) match {
		case Some((ref, _)) => ref.tell(msg)
		case None           => this ! SysRequeue(actorId, msg)
	}

	private def tellLocal(actorId: ActorId, msg: Msg): Unit = actorRef(actorId) match {
		case Some(entry) => entry.as[Msg] match {
			case Some(ref) => ref.tell(msg)
			case None      => respondUnhandledMsg(None, mismatch(actorId, entry.msgTag, msg))
		}
		case None => this ! Requeue[Msg](actorId, msg)
	}

	override def tell(msg: into[Msg], path: ActorPath): Unit = if (!isClosed) path match {
		case Local(id) if id.emptyOrSame(this.id)                 => msgStream ! (msg, None)
		case Remote(sysId, `id`)    if sysId.emptyOrSame(this.id) => msgStream ! (msg, None)
		case Local(actorId)                                       => tellLocal(actorId, msg)
		case Remote(sysId, actorId) if sysId.emptyOrSame(this.id) => tellLocal(actorId, msg)
		case Remote(sysId, _)       if sysId != id                => remoteSystem(sysId) match {
			case Some(ref) => ref.tell(msg, path)
			case None      => logError(s"ActorSystem.tell, invalid system or actor id: $path", tryFallback = true)
		}
		case _ => logError(s"ActorSystem.tell, invalid system or actor id: $path", tryFallback = true)
	}

	override def ask(msg: SystemMsg, path: ActorPath): CloseableFuture[SystemMsg] = if (!isClosed) {
		inline def sendToStream() = CloseableFuture.from(Promise[SystemMsg]().tap { p => sysStream ! (msg, Some(p)) })

		def askActor(actorId: ActorId): CloseableFuture[SystemMsg] = actorRef(actorId) match {
			case Some(entry)                             => entry.ref.ask(msg)
			case None if msg.isInstanceOf[WrappedMsg[?]] => invalidId(actorId)
			case None                                    => sendToStream()
		}

		path match {
			case Local(id)              if id.emptyOrSame(this.id)    => sendToStream()
			case Remote(sysId, `id`)    if sysId.emptyOrSame(this.id) => sendToStream()
			case Local(actorId)                                       => askActor(actorId)
			case Remote(sysId, actorId) if sysId.emptyOrSame(this.id) => askActor(actorId)
			case Remote(sysId, _)                                     => remoteSystem(sysId) match {
				case Some(ref) => ref.ask(msg, path)
				case _         => invalidId(sysId)
			}
		}
	} else ActorIsClosed[SystemMsg]

	override def ask(msg: into[Msg], path: ActorPath): CloseableFuture[Msg] = if (!isClosed) {
		inline def sendToStream() = CloseableFuture.from(Promise[Msg]().tap { p => msgStream ! (msg, Some(p)) })

		def askActor(actorId: ActorId, msg: Msg) = actorRef(actorId) match {
			case Some(entry) => entry.as[Msg] match {
				case Some(ref) => ref.ask(msg)
				case None      => unhandledMsg(mismatch(actorId, entry.msgTag, msg))
			}
			case None => invalidId(actorId)
		}

		path match {
			case Local(id)              if id.emptyOrSame(this.id)    => sendToStream()
			case Remote(sysId, `id`)    if sysId.emptyOrSame(this.id) => sendToStream()
			case Local(actorId)                                       => askActor(actorId, msg)
			case Remote(sysId, actorId) if sysId.emptyOrSame(this.id) => askActor(actorId, msg)
			case Remote(sysId, _)                                     => remoteSystem(sysId) match {
				case Some(ref) => ref.ask(msg, path)
				case _         => invalidId(sysId)
			}
		}
	} else ActorIsClosed[Msg]

	onInit { () =>
		systems.put(id, (toRemote, tags))
		actorRefs.put(id, (AnyActorRef(this), tags)) // register yourself as a valid actor
	}

	override protected def shutdown(): Future[SystemMsg] = {
		systems.asScala.foreach { case (sysId, (sys, _)) => if (sysId != id) sys.tell(SystemClosed(id)) }
		super.shutdown()
	}

	lazy val toRemote: RemoteSystem[Msg] = new RemoteSystem[Msg] {
		override val id: ActorId = self.id

		override def ask(msg: SystemMsg, path: ActorPath): CloseableFuture[SystemMsg] = self.ask(msg, path)
		override def ask(msg: into[Msg], path: ActorPath): CloseableFuture[Msg] = self.ask(msg, path)

		override def tell(msg: SystemMsg, path: ActorPath): Unit = self.tell(msg, path)
		override def tell(msg: into[Msg], path: ActorPath): Unit = self.tell(msg, path)
	}

	override def toActorData: Try[ActorData] = {
		val pauseSkipped = isClosed || isPaused
		val pausedHere = !pauseSkipped && pause()
		if (!pauseSkipped && !pausedHere && !isPaused) logWarn(s"Could not pause actor $id before persisting — the snapshot may be inconsistent", tryFallback = true)

		val data = Try {
			ActorData(
				id = id,
				msgTag = TypeKey.of(summon[ClassTag[Msg]]),
				stateTag = TypeKey.of(summon[ClassTag[Unit]]),
				state = "",
				behaviorStack = behaviorStack.toList, // Persisted top-first; recovery pushes bottom-first to recreate the original order.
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
				children = children.asScala.toSet.map { case (childId, entry) => childId -> TypeKey.of(entry.msgTag) },
				parent = ActorId.Empty,
				tags = tags.map(_.name),
				useSerialDispatch = isSerial,
				persistOnClose = persistOnClose,
				isSystem = true,
				actorRefs = actorRefs.asScala.toSet.map { case (actorId, (entry, _)) => actorId -> TypeKey.of(entry.msgTag) },
				systems = systems.asScala.keySet.toSet - id
			)
		}

		if (pausedHere) {
			if (!unpause() && isPaused) logError(s"Could not unpause actor $id after persisting — the actor remains paused", tryFallback = true)
		}

		data
	}
}

object ActorSystem {
	def apply[Msg : {ClassTag, Serializer}](id: ActorId, heartbeat: HeartBeatStrategy, tags: Set[ActorTag])(using ExecutionContext): ActorSystem[Msg] = {
		if (heartbeat.isCustom) HeartBeatStrategy.register(heartbeat)
		val newId = if (id.nonEmpty) id else ActorId.prefix("system")
		new ActorSystem[Msg](newId, heartbeat, tags + ActorTag.System).tap { _.initialize() }
	}

	inline def apply[Msg : {ClassTag, Serializer}](id: ActorId, heartbeat: HeartBeatStrategy)(using ExecutionContext): ActorSystem[Msg] =
		apply(id, heartbeat, Set.empty)

	inline def apply[Msg : {ClassTag, Serializer}](heartbeat: HeartBeatStrategy)(using ExecutionContext): ActorSystem[Msg] =
		apply(ActorId.prefix("system"), heartbeat)
}
