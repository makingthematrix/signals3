package io.github.makingthematrix.signals3.actors

import io.github.makingthematrix.signals3.{Closeable, CloseableFuture, IdGenerator, Logger, Pausable}
import io.github.makingthematrix.signals3.actors.Actor.*

import java.util.concurrent.ConcurrentHashMap
import scala.Conversion.into
import scala.concurrent.{Await, ExecutionContext, Future, Promise}
import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*
import scala.reflect.{ClassTag, TypeTest}
import scala.util.chaining.scalaUtilChainingOps
import scala.util.{Failure, Success}

class ActorSystem[Msg : ClassTag] private (
  override val id: String,
  override protected val heartbeat: HeartBeatStrategy,
  override val tags: Set[ActorTag]
)(using ec: ExecutionContext)
	extends ActorImpl[Msg, Unit](id, (), heartbeat, tags) { self =>
	import ActorPath.*
	import SystemMsg.*

	// The registries of this system's actors and of the other systems registered with it.
	// ConcurrentHashMaps: the maps are mutated only by this system's own thread (its system message
	// processing), but read - when routing `tell`/`ask` - from the arbitrary threads of the senders.
	private val actorRefs  = new ConcurrentHashMap[String, (ActorRef[Msg], Set[ActorTag])]()
	private val systems    = new ConcurrentHashMap[String, (RemoteSystem[Msg], Set[ActorTag])]()

	// The thread-safe single lookups used by the routing below. A concurrent unregistration can make
	// the entry disappear between a `contains` check and a `get` - one lookup with an Option closes that.
	private def actorRef(actorId: String): Option[ActorRef[Msg]] = Option(actorRefs.get(actorId)).map(_._1)
	private def remoteSystem(systemId: String): Option[RemoteSystem[Msg]] = Option(systems.get(systemId)).map(_._1)

	private def register(system: RemoteSystem[Msg], tags: Set[ActorTag], p: Option[Promise[SystemMsg]]): Unit =
		if (!systems.containsKey(system.id)) {
			systems.put(system.id, (system, tags))
			respondDone(p)
		} else respondInvalidId(p, system.id)

	// An initialized actor auto-registers itself with its system (see `ActorImpl`), so the id of an actor
	// built with this system in scope is usually already in `actorRefs` when an explicit `Register`
	// arrives. A `Register` with `asChild` is therefore treated as an upgrade of that self-registration
	// (it only adds the children link) rather than a conflict; a plain `Register` for a taken id
	// stays a conflict.
	private def register(ref: ActorRef[Msg], tags: Set[ActorTag], asChild: Boolean, p: Option[Promise[SystemMsg]]): Unit =
		Option(actorRefs.get(ref.id)) match {
			case Some(_) if asChild =>
				children += (ref.id -> ref)
				respond(p, Ref(ref))
			case Some(_) =>
				respondInvalidId(p, ref.id)
			case None =>
				actorRefs.put(ref.id, (ref, tags))
				if (asChild) children += (ref.id -> ref)
				respond(p, Ref(ref))
		}

	private def unregisterSystem(systemId: String, p: Option[Promise[SystemMsg]]): Unit =
		if (systems.containsKey(systemId)) {
      systems.remove(systemId)
      respondDone(p)
    } else respondInvalidId(p, systemId)

	private def unregisterActor(actorId: String, p: Option[Promise[SystemMsg]]): Unit =
		if (actorRefs.containsKey(actorId)) {
      actorRefs.remove(actorId)
      respondDone(p)
	} else respondInvalidId(p, actorId)

	override protected def removeChild(actorId: String, p: Option[Promise[SystemMsg]]): Unit = {
		if (actorRefs.containsKey(actorId)) {
			actorRefs.remove(actorId)
			if (children.contains(actorId)) super.removeChild(actorId, p) else respondDone(p)
		} else respondInvalidId(p, actorId)
	}

	// As in `ActorImpl`, `SystemMsg` cases with type parameters are matched through trusted `TypeTest`
	// instances created by `SystemMsg.trusted` - the type arguments are erased at runtime, so the tests
	// verify only the runtime class of the message and take the type arguments on trust.
	private given RegisterT: TypeTest[SystemMsg, Register[Msg]] = trusted[SystemMsg, Register[Msg]]
	private given RequeueT: TypeTest[SystemMsg, Requeue[Msg]] = trusted[SystemMsg, Requeue[Msg]]
	private given RegisterSystemT: TypeTest[SystemMsg, RegisterSystem[Msg]] = trusted[SystemMsg, RegisterSystem[Msg]]
	private given SysRequeueT: TypeTest[SystemMsg, SysRequeue] = trusted[SystemMsg, SysRequeue]

	override protected def processSysEntry(msg: SysEntry): Unit = msg match {
		case (SystemClosed(systemId), p)     => unregisterSystem(systemId, p)
		case (UnregisterSystem(systemId), p) => unregisterSystem(systemId, p)
		case (RegisterSystemT(reg), p)       => register(reg.system, reg.tags, p)
		case (RegisterT(reg), p)             => register(reg.actor, reg.tags, reg.asChild, p)
		case (RegisterAsChildT(reg), p)      => register(reg.actor, reg.tags, true, p)
		case (Unregister(actorId), p)        => unregisterActor(actorId, p)
		case (AskForRef(actorId, systemId, _), p) if (systemId == "" || systemId == id) && actorId.nonEmpty =>
			Option(actorRefs.get(actorId)) match {
			case Some((ref, _)) => respond(p, Ref(ref))
			case None => respondInvalidId(p, actorId)
			}
		case (AskForRef("", systemId, tags), p) if (systemId == "" || systemId == id) && tags.nonEmpty =>
			actorRefs.asScala.values.collectFirst { case (ref, ts) if tags.subsetOf(ts) => ref } match {
			case Some(ref) => respond(p, Ref(ref))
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
			Option(actorRefs.get(actorId)) match {
			case Some((ref, _)) =>
				sender ! Ref(ref)
				respondDone(p)
			case None =>
				// Don't send InvalidId to sender - just fail the promise consistently
				respondInvalidId(p, actorId)
			}
		case (AskForRefAsync(sender, "", systemId, tags), p) if (systemId == "" || systemId == id) && tags.nonEmpty =>
			actorRefs.asScala.values.collectFirst { case (ref, ts) if tags.subsetOf(ts) => ref } match {
			case Some(ref) => sender ! Ref(ref); respondDone(p)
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
		case (RequeueT(rq), p) =>
			actorRef(rq.actorId) match {
			case Some(ref)            => ref ! rq.msg
			case None if rq.tryNumber < 2 => this ! Requeue(rq.actorId, rq.msg, rq.tryNumber + 1) // requeue
			case None                => respondInvalidId(p, rq.actorId)
			}
		case (SysRequeueT(rq), p) =>
			actorRef(rq.actorId) match {
			case Some(ref)            => ref ! rq.msg
			case None if rq.tryNumber < 2 => this ! SysRequeue(rq.actorId, rq.msg, rq.tryNumber + 1) // requeue
			case None                => respondInvalidId(p, rq.actorId)
			}
		case _ => super.processSysEntry(msg)
	}

	override protected def spawn(data: Spawn, p: Option[Promise[SystemMsg]]): Unit =
		if (children.contains(data.actorId)) respondInvalidId(p, data.actorId)
		else respondInvalidState(p, id, Some("a system can't spawn children - create the child with an explicit state and register it with RegisterAsChild"))

	def tell(msg: SystemMsg, path: ActorPath): Unit = if (!isClosed) path match {
		case Direct                => systemStream ! (msg, None)
		case Local(`id`)           => systemStream ! (msg, None)
		case Remote("", `id`)      => systemStream ! (msg, None)
		case Remote(`id`, `id`)    => systemStream ! (msg, None)
		case Local(actorId)        => actorRef(actorId) match {
			case Some(ref) => ref.tell(msg)
			case None      => this ! SysRequeue(actorId, msg)
		}
		case Remote("", actorId)   => actorRef(actorId) match {
			case Some(ref) => ref.tell(msg)
			case None      => this ! SysRequeue(actorId, msg)
		}
		case Remote(`id`, actorId) => actorRef(actorId) match {
			case Some(ref) => ref.tell(msg)
			case None      => this ! SysRequeue(actorId, msg)
		}
		case Remote(systemId, _) if systemId != id => remoteSystem(systemId) match {
			case Some(ref) => ref.tell(msg, path)
			case None      => Logger.error(s"ActorSystem.tell, invalid system or actor id: $path")
		}
		case _ => Logger.error(s"ActorSystem.tell, invalid system or actor id: $path")
	}

	override def tell(msg: SystemMsg): Unit = tell(msg, Direct)

	override def tell(msg: into[Msg], path: ActorPath): Unit = if (!isClosed) path match {
		case Direct                => msgStream ! (msg, None)
		case Local(`id`)           => msgStream ! (msg, None)
		case Remote("", `id`)      => msgStream ! (msg, None)
		case Remote(`id`, `id`)    => msgStream ! (msg, None)
		case Local(actorId)        => actorRef(actorId) match {
			case Some(ref) => ref.tell(msg)
			case None      => this ! Requeue(actorId, msg)
		}
		case Remote("", actorId)   => actorRef(actorId) match {
			case Some(ref) => ref.tell(msg)
			case None      => this ! Requeue(actorId, msg)
		}
		case Remote(`id`, actorId) => actorRef(actorId) match {
			case Some(ref) => ref.tell(msg)
			case None      => this ! Requeue(actorId, msg)
		}
		case Remote(systemId, _) if systemId != id => remoteSystem(systemId) match {
			case Some(ref) => ref.tell(msg, path)
			case None      => Logger.error(s"ActorSystem.tell, invalid system or actor id: $path")
		}
		case _ => Logger.error(s"ActorSystem.tell, invalid system or actor id: $path")
	}

	def ask(msg: SystemMsg, path: ActorPath): CloseableFuture[SystemMsg] = if (!isClosed) {
		inline def sendToStream() = CloseableFuture.from(Promise[SystemMsg]().tap { p => systemStream ! (msg, Some(p)) })
		path match {
			case Direct                => sendToStream()
			case Local(`id`)           => sendToStream()
			case Remote("", `id`)      => sendToStream()
			case Remote(`id`, `id`)    => sendToStream()
			case Local(actorId)        => actorRef(actorId) match {
				case Some(ref) => ref.ask(msg)
				case None      => sendToStream()
			}
			case Remote("", actorId)   => actorRef(actorId) match {
				case Some(ref) => ref.ask(msg)
				case None      => sendToStream()
			}
			case Remote(`id`, actorId) => actorRef(actorId) match {
				case Some(ref) => ref.ask(msg)
				case None      => sendToStream()
			}
			case Remote(systemId, _)   => remoteSystem(systemId) match {
				case Some(ref) if systemId != id => ref.ask(msg, path)
				case _                          => invalidId(systemId)
			}
		}
	} else ActorIsClosed[SystemMsg]

	override def ask(msg: SystemMsg): CloseableFuture[SystemMsg] = ask(msg, Direct)

	override def ask(msg: into[Msg], path: ActorPath): CloseableFuture[Msg] = if (!isClosed) {
		inline def sendToStream() = CloseableFuture.from(Promise[Msg]().tap { p => msgStream ! (msg, Some(p)) })
		path match {
			case Direct                => sendToStream()
			case Local(`id`)           => sendToStream()
			case Remote("", `id`)      => sendToStream()
			case Remote(`id`, `id`)    => sendToStream()
			case Local(actorId)        => actorRef(actorId) match {
				case Some(ref) => ref.ask(msg)
				case None      => invalidId(actorId)
			}
			case Remote(systemId, actorId) if (systemId == "" || systemId == id) => actorRef(actorId) match {
				case Some(ref) => ref.ask(msg)
				case None      => invalidId(actorId)
			}
			case Remote(systemId, _)   => remoteSystem(systemId) match {
				case Some(ref) if systemId != id => ref.ask(msg, path)
				case _                          => invalidId(systemId)
			}
		}
	} else ActorIsClosed[Msg]

	onInit { () =>
		systems.put(id, (toRemote, tags))
		actorRefs.put(id, (LocalActorRef(this), tags)) // register yourself as a valid actor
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
