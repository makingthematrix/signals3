package io.github.makingthematrix.signals3.actors

import io.github.makingthematrix.signals3.{CloseableFuture, IdGenerator, Logger}
import io.github.makingthematrix.signals3.actors.Actor.*

import java.util.concurrent.ConcurrentHashMap
import scala.Conversion.into
import scala.concurrent.{ExecutionContext, Future, Promise}
import scala.jdk.CollectionConverters.*
import scala.reflect.{ClassTag, TypeTest}
import scala.util.chaining.scalaUtilChainingOps
import scala.util.{Failure, Success}

/** Registers actors by id and discovery tags and routes messages by path. Registered actors may
  * have different protocols. Use `inform` or `inquire` for a destination with another protocol.
  * @tparam Msg the protocol of the system's ordinary typed routes, not of every registered actor;
  *             see Message types in [[Actor]]. */
class ActorSystem[Msg : ClassTag] private (
  override val id: String,
  override protected val heartbeat: HeartBeatStrategy,
  override val tags: Set[ActorTag]
)(using ec: ExecutionContext)
	extends ActorImpl[Msg, Unit](id, (), heartbeat, tags) { self =>
	import ActorPath.*
	import AnyActorRef.*
	import SystemMsg.*

	// The registries of this system's actors and of the other systems registered with it.
	// ConcurrentHashMaps: the maps are mutated only by this system's own thread (its system message
	// processing), but read - when routing `tell`/`ask` - from the arbitrary threads of the senders.
	private val actorRefs  = new ConcurrentHashMap[String, (entry: AnyActorRef, tags: Set[ActorTag])]()
	private val systems    = new ConcurrentHashMap[String, (RemoteSystem[Msg], Set[ActorTag])]()

	// The thread-safe single lookups used by the routing below. A concurrent unregistration can make
	// the entry disappear between a `contains` check and a `get` - one lookup with an Option closes that.
	private def actorRef(actorId: String): Option[AnyActorRef] = Option(actorRefs.get(actorId)).map(_.entry)
	private def actorRef(tags: Set[ActorTag]): Option[AnyActorRef] =
		actorRefs.asScala.values.collectFirst { case (entry, registered) if tags.subsetOf(registered) => entry }
	private def remoteSystem(systemId: String): Option[RemoteSystem[Msg]] = Option(systems.get(systemId)).map(_._1)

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
				respond(p, entry.toRef)
		}

	private def unregisterSystem(systemId: String, p: Option[Promise[SystemMsg]]): Unit =
		if (systems.containsKey(systemId)) {
      systems.remove(systemId)
      respondDone(p)
    } else respondInvalidId(p, systemId)

	override protected def removeChild(actorId: String, p: Option[Promise[SystemMsg]]): Unit = {
		if (actorRefs.containsKey(actorId)) {
			actorRefs.remove(actorId)
			if (children.containsKey(actorId)) super.removeChild(actorId, p) else respondDone(p)
		} else respondInvalidId(p, actorId)
	}

	// Only peer-system registration still trusts the erased protocol of the RemoteSystem.
	private given RegisterSystemT: TypeTest[SystemMsg, RegisterSystem[Msg]] = trusted[SystemMsg, RegisterSystem[Msg]]

	override protected def processSysEntry(msg: SysEntry): Unit = msg match {
		case (SystemClosed(systemId), p)     => unregisterSystem(systemId, p)
		case (UnregisterSystem(systemId), p) => unregisterSystem(systemId, p)
		case (RegisterSystemT(reg), p)       => register(reg.system, reg.tags, p)
		case (reg: Register[?], p)           => register((reg.ref, reg.msgTag), reg.tags, reg.asChild, p)
		case (reg: RegisterAsChild[?], p)    => register(AnyActorRef(reg), reg.tags, true, p)
		case (AskForRef(actorId, systemId, _), p) if (systemId == "" || systemId == id) && actorId.nonEmpty =>
			actorRef(actorId) match {
			case Some(entry) => respond(p, entry.toRef)
			case None => respondInvalidId(p, actorId)
			}
		case (AskForRef("", systemId, tags), p) if (systemId == "" || systemId == id) && tags.nonEmpty =>
			actorRef(tags) match {
			case Some(entry) => respond(p, entry.toRef)
			case None     => respondNoRefFoundForTags(p, tags)
			}
		case (AskForRef(actorId, systemId, _), p) if systemId.nonEmpty && systemId != id =>
			remoteSystem(systemId) match {
			case None => respondInvalidId(p, systemId)
			case Some(system) =>
				respond(p, system.ask(AskForRef(actorId)).flatMap {
					case Ref(ref) =>
						CloseableFuture.successful(Ref(RemoteActorRef(ActorPath.Remote(systemId, actorId), toRemote)))
					case _ => invalidId(actorId) // Handle unexpected responses
				})
			}
		case (AskForSystem(systemId, tags), p) if (systemId == "" && tags.isEmpty) || systemId == id =>
			respond(p, Ref(LocalActorRef(this)))
		case (AskForSystem(systemId, tags), p) if systemId.nonEmpty =>
			remoteSystem(systemId) match {
			case Some(ref) => respond(p, Ref(RemoteActorRef(ActorPath.Remote(systemId, systemId), ref)))
			case None      => respondInvalidId(p, systemId)
			}
		case (AskForSystem("", tags), p) if tags.nonEmpty =>
			systems.asScala.values.collectFirst { case (ref, ts) if tags.subsetOf(ts) => ref } match {
			case Some(ref) => respond(p, Ref(RemoteActorRef(ActorPath.Remote(ref.id, ref.id), ref)))
			case None      => respondNoRefFoundForTags(p, tags)
			}
		case (AskForRefAsync(sender, actorId, systemId, _), p) if (systemId == "" || systemId == id) && actorId.nonEmpty =>
			actorRef(actorId) match {
			case Some(entry) =>
				sender ! entry.toRef
				respondDone(p)
			case None =>
				// Don't send InvalidId to sender - just fail the promise consistently
				respondInvalidId(p, actorId)
			}
		case (AskForRefAsync(sender, "", systemId, tags), p) if (systemId == "" || systemId == id) && tags.nonEmpty =>
			actorRef(tags) match {
			case Some(entry) => sender ! entry.toRef; respondDone(p)
			case None      => respondNoRefFoundForTags(p, tags)
			}
		case (AskForRefAsync(sender, actorId, systemId, _), p) if systemId.nonEmpty && systemId != id =>
			remoteSystem(systemId) match {
			case None =>
				respond(p, invalidId(systemId))
			case Some(system) =>
				system.ask(AskForRef(actorId)).onComplete {
					case Success(Ref(ref)) =>
						sender ! Ref(RemoteActorRef(ActorPath.Remote(systemId, actorId), toRemote))
						respondDone(p)
					case Success(msg) => respondUnhandledMsg(p, msg.toString) // the only successful response should be RemoteSystemMsg.Ref
					case Failure(_: Actor.InvalidIdException) => respond(p, invalidId(actorId))
					case Failure(t) => p.foreach(_.failure(t))
				}
			}
		case (AskForSystemAsync(sender, systemId, tags), p) if (systemId == "" && tags.isEmpty) || systemId == id =>
			sender ! Ref(LocalActorRef(this))
			respondDone(p)
		case (AskForSystemAsync(sender, systemId, tags), p) if systemId.nonEmpty =>
			remoteSystem(systemId) match {
			case Some(ref) =>
				sender ! Ref(RemoteActorRef(ActorPath.Remote(systemId, systemId), ref))
				respondDone(p)
			case None => respondInvalidId(p, systemId)
			}
		case (AskForSystemAsync(sender, "", tags), p) if tags.nonEmpty =>
			systems.asScala.values.collectFirst { case (ref, ts) if tags.subsetOf(ts) => ref } match {
			case Some(ref) =>
				sender ! Ref(RemoteActorRef(ActorPath.Remote(ref.id, ref.id), ref))
				respondDone(p)
			case None => respondNoRefFoundForTags(p, tags)
			}
		case (rq: Requeue[m], p) => requeue[m](rq, p)
		case (rq: SysRequeue, p) =>
			actorRef(rq.actorId) match {
			case Some(entry)          => entry.ref ! rq.msg
			case None if rq.tryNumber < 2 => this ! SysRequeue(rq.actorId, rq.msg, rq.tryNumber + 1) // requeue
			case None                => respondInvalidId(p, rq.actorId)
			}
		case _ => super.processSysEntry(msg)
	}

	private def requeue[M](rq: Requeue[M], p: Option[Promise[SystemMsg]]): Unit =
		actorRef(rq.actorId) match {
			case Some(entry) => entry.as[M](using rq.msgTag) match {
				case Some(ref) => ref.tell(rq.msg); respondDone(p)
				case None      => respondUnhandledMsg(p, mismatch(entry.id, entry.msgTag, rq.msg))
			}
			case None if rq.tryNumber < 2 => systemStream ! (Requeue[M](rq.actorId, rq.msg, rq.tryNumber + 1)(using rq.msgTag), p)
			case None => respondInvalidId(p, rq.actorId)
		}

	override protected def spawn(data: Spawn, p: Option[Promise[SystemMsg]]): Unit =
		if (children.containsKey(data.actorId)) respondInvalidId(p, data.actorId)
		else respondInvalidState(p, id, Some("a system can't spawn children - create the child with an explicit state and register it with RegisterAsChild"))


	/** A typed route only when the caller and this system declare the same protocol. */
	private[actors] def typed[M](using tag: ClassTag[M]): Option[ActorSystem[M]] =
		if (tag == summon[ClassTag[Msg]]) Some(this.asInstanceOf[ActorSystem[M]]) else None
		
	override def tell(msg: SystemMsg, path: ActorPath): Unit = if (!isClosed) path match {
		case Local(id) if id.isEmpty || id == this.id             => systemStream ! (msg, None)
		case Remote(sysId, `id`) if sysId.isEmpty || sysId == id  => systemStream ! (msg, None)
		case Local(actorId)                                       => tellLocal(actorId, msg)
		case Remote(sysId, actorId) if sysId == "" || sysId == id => tellLocal(actorId, msg)
		case Remote(sysId, _) if sysId != id                      => remoteSystem(sysId) match {
			case Some(ref) => ref.tell(msg, path)
			case None      => Logger.error(s"ActorSystem.tell, invalid system or actor id: $path")
		}
		case _ => Logger.error(s"ActorSystem.tell, invalid system or actor id: $path")
	}

	private def tellLocal(actorId: String, msg: SystemMsg): Unit = actorRef(actorId) match {
		case Some((ref, _)) => ref.tell(msg)
		case None           => this ! SysRequeue(actorId, msg)
	}

	private def tellLocal(actorId: String, msg: Msg): Unit = actorRef(actorId) match {
		case Some(entry) => entry.as[Msg] match {
			case Some(ref) => ref.tell(msg)
			case None      => respondUnhandledMsg(None, mismatch(actorId, entry.msgTag, msg))
		}
		case None => this ! Requeue[Msg](actorId, msg)
	}

	override def tell(msg: into[Msg], path: ActorPath): Unit = if (!isClosed) path match {
		case Local(id) if id.isEmpty || id == this.id             => msgStream ! (msg, None)
		case Remote(sysId, `id`) if sysId.isEmpty || sysId == id  => msgStream ! (msg, None)
		case Local(actorId)                                       => tellLocal(actorId, msg)
		case Remote(sysId, actorId) if sysId == "" || sysId == id => tellLocal(actorId, msg)
		case Remote(sysId, _) if sysId != id                      => remoteSystem(sysId) match {
			case Some(ref) => ref.tell(msg, path)
			case None      => Logger.error(s"ActorSystem.tell, invalid system or actor id: $path")
		}
		case _ => Logger.error(s"ActorSystem.tell, invalid system or actor id: $path")
	}

	override def ask(msg: SystemMsg, path: ActorPath): CloseableFuture[SystemMsg] = if (!isClosed) {
		inline def sendToStream() = CloseableFuture.from(Promise[SystemMsg]().tap { p => systemStream ! (msg, Some(p)) })

		def askActor(actorId: String): CloseableFuture[SystemMsg] = actorRef(actorId) match {
			case Some(entry)                             => entry.ref.ask(msg)
			case None if msg.isInstanceOf[WrappedMsg[?]] => invalidId(actorId)
			case None                                    => sendToStream()
		}

		path match {
			case Local(id) if id.isEmpty || id == this.id               => sendToStream()
			case Remote(sysId, `id`) if sysId.isEmpty || sysId == id    => sendToStream()
			case Local(actorId)                                         => askActor(actorId)
			case Remote(sysId, actorId) if sysId.isEmpty || sysId == id => askActor(actorId)
			case Remote(sysId, _)                                       => remoteSystem(sysId) match {
				case Some(ref) => ref.ask(msg, path)
				case _         => invalidId(sysId)
			}
		}
	} else ActorIsClosed[SystemMsg]

	override def ask(msg: into[Msg], path: ActorPath): CloseableFuture[Msg] = if (!isClosed) {
		inline def sendToStream() = CloseableFuture.from(Promise[Msg]().tap { p => msgStream ! (msg, Some(p)) })

		def askActor(actorId: String, msg: Msg) = actorRef(actorId) match {
			case Some(entry) => entry.as[Msg] match {
				case Some(ref) => ref.ask(msg)
				case None      => unhandledMsg(mismatch(actorId, entry.msgTag, msg))
			}
			case None => invalidId(actorId)
		}

		path match {
			case Local(id) if id.isEmpty || id == this.id             => sendToStream()
			case Remote(sysId, `id`) if sysId.isEmpty || sysId == id  => sendToStream()
			case Local(actorId)                                       => askActor(actorId, msg)
			case Remote(sysId, actorId) if sysId == "" || sysId == id => askActor(actorId, msg)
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
		systems.asScala.foreach { case (systemId, (sys, _)) => if (systemId != id) sys.tell(SystemClosed(id)) }
		super.shutdown()
	}

	lazy val toRemote: RemoteSystem[Msg] = new RemoteSystem[Msg] {
		override val id: String = self.id

		override def ask(msg: SystemMsg, path: ActorPath): CloseableFuture[SystemMsg] = self.ask(msg, path)

		override def tell(msg: SystemMsg, path: ActorPath): Unit = self.tell(msg, path)

		override def ask(msg: into[Msg], path: ActorPath): CloseableFuture[Msg] = self.ask(msg, path)

		override def tell(msg: into[Msg], path: ActorPath): Unit = self.tell(msg, path)
	}
}

object ActorSystem {
	def apply[Msg : ClassTag](id: String, heartbeat: HeartBeatStrategy, tags: Set[ActorTag])(using ExecutionContext): ActorSystem[Msg] = {
		assert(id != "")
		new ActorSystem[Msg](id, heartbeat, tags + ActorTag.System).tap { _.initialize() }
	}

	inline def apply[Msg : ClassTag](id: String, heartbeat: HeartBeatStrategy)(using ExecutionContext): ActorSystem[Msg] =
		apply(id, heartbeat, Set.empty)

	inline def apply[Msg : ClassTag](heartbeat: HeartBeatStrategy)(using ExecutionContext): ActorSystem[Msg] =
		apply(IdGenerator.generate("system"), heartbeat)
}
