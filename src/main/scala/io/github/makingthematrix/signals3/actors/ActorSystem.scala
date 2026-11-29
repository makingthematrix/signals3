package io.github.makingthematrix.signals3.actors

import io.github.makingthematrix.signals3.{Behaviors, CloseableFuture, IdGenerator}
import io.github.makingthematrix.signals3.actors.Actor.*

import scala.Conversion.into
import scala.concurrent.{ExecutionContext, Future, Promise}
import scala.reflect.{ClassTag, TypeTest}
import scala.util.chaining.scalaUtilChainingOps
import scala.util.{Failure, Success}
import scala.collection.mutable

final class ActorSystem[Msg, State] private (
  override val id: String,
  state: State,
  override protected val heartbeat: HeartBeatStrategy,
  override val tags: Set[ActorTag]
)(using ec: ExecutionContext, msgTag: ClassTag[Msg], stateTag: ClassTag[State])
	extends ActorImpl[Msg, State](id, state, heartbeat, tags) { self =>
	import ActorPath.*
	import SystemMsg.*

	private val actorRefs  = new mutable.HashMap[String, (ActorRef[Msg], Set[ActorTag])]()
	private val systems    = new mutable.HashMap[String, (RemoteSystem[Msg], Set[ActorTag])]

	private def register(system: RemoteSystem[Msg], tags: Set[ActorTag], p: Option[Promise[SystemMsg]]): Unit =
		if (!systems.contains(system.id)) {
			systems += (system.id -> (system, tags))
			respond(p, Done)
		} else respond(p, invalidId(system.id))

	private def register(actor: Actor[Msg, ?], tags: Set[ActorTag], p: Option[Promise[SystemMsg]]): Unit =
		if (!actorRefs.contains(actor.id)) {
			val ref = new LocalActorRef(actor)
			actorRefs += (actor.id -> (ref, tags))
			respond(p, Ref(ref))
		} else respond(p, invalidId(actor.id))

	private def unregisterSystem(systemId: String, p: Option[Promise[SystemMsg]]): Unit =
		if (systems.contains(systemId)) {
      systems -= systemId
      respond(p, Done)
    } else respond(p, invalidId(systemId))

	private def unregisterActor(actorId: String, p: Option[Promise[SystemMsg]]): Unit =
		if (actorRefs.contains(actorId)) {
			actorRefs -= actorId
			respond(p, Done)
	} else respond(p, invalidId(actorId))

	override protected def removeChild(actorId: String, p: Option[Promise[SystemMsg]]): Unit = {
		if (actorRefs.contains(actorId)) {
			actorRefs -= actorId
			if (children.contains(actorId)) super.removeChild(actorId, p) else respond(p, Done)
		} else respond(p, invalidId(actorId))
	}
	
	// As in `ActorImpl`, `SystemMsg` cases with type parameters are matched through trusted `TypeTest`
	// instances created by `SystemMsg.trusted` - the type arguments are erased at runtime, so the tests
	// verify only the runtime class of the message and take the type arguments on trust.
	private given RegisterT: TypeTest[SystemMsg, Register[Msg, State]] = trusted[SystemMsg, Register[Msg, State]]
	private given RequeueT: TypeTest[SystemMsg, Requeue[Msg]] = trusted[SystemMsg, Requeue[Msg]]
	private given RegisterSystemT: TypeTest[SystemMsg, RegisterSystem[Msg]] = trusted[SystemMsg, RegisterSystem[Msg]]
	private given SysRequeueT: TypeTest[SystemMsg, SysRequeue] = trusted[SystemMsg, SysRequeue]

	override protected def processSysEntry(msg: SysEntry): Unit = msg match {
		case (SystemClosed(systemId), p)     => unregisterSystem(systemId, p)
		case (UnregisterSystem(systemId), p) => unregisterSystem(systemId, p)
		case (RegisterSystemT(reg), p)       => register(reg.system, reg.tags, p)
		case (RegisterT(reg), p)             => register(reg.actor, reg.tags, p)
		case (Unregister(actorId), p)        => unregisterActor(actorId, p)
		case (AskForRef(actorId, systemId, _), p) if (systemId == "" || systemId == id) && actorId.nonEmpty =>
			actorRefs.get(actorId) match {
				case Some((ref, _)) => respond(p, Ref(ref))
				case None => respond(p, invalidId(actorId))
			}
		case (AskForRef("", systemId, tags), p) if (systemId == "" || systemId == id) && tags.nonEmpty =>
			val refOpt = actorRefs.values.collectFirst { case (ref, ts) if tags.subsetOf(ts) => ref }
			refOpt match {
				case Some(ref) => respond(p, Ref(ref))
				case None      => respond(p, noRefFound(tags))
			}
		case (AskForRef(actorId, systemId, _), p) if systemId.nonEmpty && systemId != id =>
			systems.get(systemId) match {
				case None => respond(p, invalidId(systemId))
				case Some((system, _)) =>
					respond(p, system.ask(AskForRef(actorId)).flatMap {
						case Ref(ref) =>
							CloseableFuture.successful(Ref(RemoteActorRef(ActorPath.Remote(systemId, actorId), toRemote)))
						case _ => invalidId(actorId) // Handle unexpected responses
					})
			}
		case (AskForSystem(systemId, tags), p) if (systemId == "" && tags.isEmpty) || systemId == id =>
			respond(p, Ref(LocalActorRef(this)))
		case (AskForSystem(systemId, tags), p) if systemId.nonEmpty =>
			systems.get(systemId) match {
				case Some((ref, _)) => respond(p, Ref(RemoteActorRef(ActorPath.Remote(systemId, systemId), ref)))
				case None          => respond(p, invalidId(systemId))
			}
		case (AskForSystem("", tags), p) if tags.nonEmpty =>
			val refOpt = systems.values.collectFirst { case (ref, ts) if tags.subsetOf(ts) => ref }
			refOpt match {
				case Some(ref) => respond(p, Ref(RemoteActorRef(ActorPath.Remote(ref.id, ref.id), ref)))
				case None      => respond(p, noRefFound(tags))
			}
		case (AskForRefAsync(sender, actorId, systemId, _), p) if (systemId == "" || systemId == id) && actorId.nonEmpty =>
			actorRefs.get(actorId) match {
				case Some((ref, _)) =>
					sender ! Ref(ref)
					respond(p, Done)
				case None =>
					// Don't send InvalidId to sender - just fail the promise consistently
					respond(p, invalidId(actorId))
			}
		case (AskForRefAsync(sender, "", systemId, tags), p) if (systemId == "" || systemId == id) && tags.nonEmpty =>
			val refOpt = actorRefs.values.collectFirst { case (ref, ts) if tags.forall(ts.contains) => ref }
			refOpt match {
				case Some(ref) => sender ! Ref(ref); respond(p, Done)
				case None      => respond(p, noRefFound(tags))
			}
		case (AskForRefAsync(sender, actorId, systemId, _), p) if systemId.nonEmpty && systemId != id  =>
			systems.get(systemId) match {
				case None =>
					respond(p, invalidId(systemId))
				case Some((system, _)) =>
					system.ask(AskForRef(actorId)).onComplete {
						case Success(Ref(ref)) =>
							sender ! Ref(RemoteActorRef(ActorPath.Remote(systemId, actorId), toRemote))
							respond(p, Done)
						case Success(msg) =>
							respond(p, unhandledMsg[SystemMsg](msg.toString)) // the only successful response should be RemoteSystemMsg.Ref
						case Failure(_: Actor.InvalidIdException) =>
							respond(p, invalidId(actorId))
						case Failure(t) =>
							p.foreach(_.failure(t))
					}
			}
		case (AskForSystemAsync(sender, systemId, tags), p) if (systemId == "" && tags.isEmpty) || systemId == id =>
			sender ! Ref(LocalActorRef(this))
			respond(p, Done)
		case (AskForSystemAsync(sender, systemId, tags), p) if systemId.nonEmpty =>
			systems.get(systemId) match {
				case Some((ref, _)) =>
					sender ! Ref(RemoteActorRef(ActorPath.Remote(systemId, systemId), ref))
					respond(p, Done)
				case None => respond(p, invalidId(systemId))
			}
		case (AskForSystemAsync(sender, "", tags), p) if tags.nonEmpty =>
			val refOpt = systems.values.collectFirst { case (ref, ts) if tags.forall(ts.contains) => ref }
			refOpt match {
				case Some(ref) =>
					sender ! Ref(RemoteActorRef(ActorPath.Remote(ref.id, ref.id), ref))
					respond(p, Done)
				case None      => respond(p, noRefFound(tags))
			}
		case (RequeueT(rq), p) =>
			actorRefs.get(rq.actorId) match {
				case Some((ref, _))           => ref ! rq.msg
				case None if rq.tryNumber < 2 => this ! Requeue(rq.actorId, rq.msg, rq.tryNumber + 1) // requeue
				case None                     => respond(p, invalidId(rq.actorId))
			}
		case (SysRequeueT(rq), p) =>
			actorRefs.get(rq.actorId) match {
				case Some((ref, _))           => ref ! rq.msg
				case None if rq.tryNumber < 2 => this ! SysRequeue(rq.actorId, rq.msg, rq.tryNumber + 1) // requeue
				case None                     => respond(p, invalidId(rq.actorId))
			}
		case _ => super.processSysEntry(msg)
	}

	override protected def spawn(data: Spawn[State], p: Option[Promise[SystemMsg]] = None): Unit =
		if (children.contains(data.actorId)) respond(p, invalidId(data.actorId)) else {
			val b1 = ActorBuilder[Msg, State](data.state.getOrElse(this.state))
				.withIdIf(data.actorId.nonEmpty, data.actorId)
				.withHeartbeat(data.heartbeat.getOrElse(this.heartbeat))
				.withTags(tags + ActorTag.Child)
				.withParent(this)
				.withSystem(this)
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
			val child = LocalActorRef(b4.build())
			children = children + (child.id -> child)
			respond(p, NewChild(child))
		}

	def tell(msg: SystemMsg, path: ActorPath): Unit = if (!isClosed) path match {
		case Direct                => systemStream ! (msg, None)
		case Local(`id`)           => systemStream ! (msg, None)
		case Remote("", `id`)      => systemStream ! (msg, None)
		case Remote(`id`, `id`)    => systemStream ! (msg, None)
		case Local(actorId)        => if (actorRefs.contains(actorId)) actorRefs(actorId)._1.tell(msg) else this ! SysRequeue(actorId, msg)
		case Remote("", actorId)   => if (actorRefs.contains(actorId)) actorRefs(actorId)._1.tell(msg) else this ! SysRequeue(actorId, msg)
		case Remote(`id`, actorId) => if (actorRefs.contains(actorId)) actorRefs(actorId)._1.tell(msg) else this ! SysRequeue(actorId, msg)
		case Remote(systemId, _) if systemId != id && systems.contains(systemId) => systems(systemId)._1.tell(msg, path)
		case _ => // invalid system or actor id
	}

	override def tell(msg: SystemMsg): Unit = tell(msg, Direct)

	override def tell(msg: into[Msg], path: ActorPath): Unit = if (!isClosed) path match {
		case Direct                => msgStream ! (msg, None)
		case Local(`id`)           => msgStream ! (msg, None)
		case Remote("", `id`)      => msgStream ! (msg, None)
		case Remote(`id`, `id`)    => msgStream ! (msg, None)
		case Local(actorId)        => if (actorRefs.contains(actorId)) actorRefs(actorId)._1.tell(msg) else this ! Requeue(actorId, msg)
		case Remote("", actorId)   => if (actorRefs.contains(actorId)) actorRefs(actorId)._1.tell(msg) else this ! Requeue(actorId, msg)
		case Remote(`id`, actorId) => if (actorRefs.contains(actorId)) actorRefs(actorId)._1.tell(msg) else this ! Requeue(actorId, msg)
		case Remote(systemId, _) if systemId != id && systems.contains(systemId) => systems(systemId)._1.tell(msg, path)
		case _ => // invalid system or actor id
	}

	def ask(msg: SystemMsg, path: ActorPath): CloseableFuture[SystemMsg] = if (!isClosed) {
		inline def sendToStream() = CloseableFuture.from(Promise[SystemMsg]().tap { p => systemStream ! (msg, Some(p)) })
		path match {
			case Direct                => sendToStream()
			case Local(`id`)           => sendToStream()
			case Remote("", `id`)      => sendToStream()
			case Remote(`id`, `id`)    => sendToStream()
			case Local(actorId)        => if (actorRefs.contains(actorId)) actorRefs(actorId)._1.ask(msg) else sendToStream()
			case Remote("", actorId)   => if (actorRefs.contains(actorId)) actorRefs(actorId)._1.ask(msg) else sendToStream()
			case Remote(`id`, actorId) => if (actorRefs.contains(actorId)) actorRefs(actorId)._1.ask(msg) else sendToStream()
			case Remote(systemId, _)   => if (systemId != id && systems.contains(systemId)) systems(systemId)._1.ask(msg, path) else invalidId(systemId)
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
			case Local(actorId)        if actorRefs.contains(actorId) => actorRefs(actorId)._1.ask(msg)
			case Local(actorId)        => invalidId(actorId)
			case Remote(systemId, actorId) if (systemId == "" || systemId == id) && actorRefs.contains(actorId) => actorRefs(actorId)._1.ask(msg)
			case Remote(systemId, actorId) if (systemId == "" || systemId == id) => invalidId(actorId)
			case Remote(systemId, _)   if systemId != id && systems.contains(systemId) => systems(systemId)._1.ask(msg, path)
			case Remote(systemId, _) => invalidId(systemId)
		}
	} else ActorIsClosed[Msg]
	
	onInit { () =>
		systems += (id -> (toRemote, tags))
		actorRefs += (id -> (LocalActorRef(this), tags)) // register yourself as a valid actor
	}

	override protected def shutdown(): Future[SystemMsg] = {
		systems.foreach { case (systemId, (sys, _)) => if (systemId != id) sys.tell(SystemClosed(id)) }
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
	def apply[Msg, State](id: String, state: State, heartbeat: HeartBeatStrategy, tags: Set[ActorTag])
	                     (using ec: ExecutionContext, msgTag: ClassTag[Msg], stateTag: ClassTag[State]): ActorSystem[Msg, State] = {
		assert(id != "")
		new ActorSystem[Msg, State](id, state, heartbeat, tags + ActorTag.System).tap { _.initialize() }
	}

	inline def apply[Msg, State](id: String, state: State, heartbeat: HeartBeatStrategy)
	                        (using ec: ExecutionContext, msgTag: ClassTag[Msg], stateTag: ClassTag[State]): ActorSystem[Msg, State] =
		apply(id, state, heartbeat, Set.empty)

	inline def apply[Msg, State](state: State, heartbeat: HeartBeatStrategy)
	                            (using ec: ExecutionContext, msgTag: ClassTag[Msg], stateTag: ClassTag[State]): ActorSystem[Msg, State] =
		apply(IdGenerator.generate("system"), state, heartbeat)
}
