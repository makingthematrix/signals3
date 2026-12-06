package io.github.makingthematrix.signals3.actors

import Actor.InvalidIdException
import io.github.makingthematrix.signals3.Behaviors.PF
import SystemMsg.*
import io.github.makingthematrix.signals3.{Behaviors, Closeable, Logger, Pausable, Signal}
import io.github.makingthematrix.signals3.Utils.*

import scala.concurrent.{ExecutionContext, TimeoutException}
import scala.reflect.ClassTag
import scala.concurrent.duration.{DurationInt, FiniteDuration}
import scala.util.{Failure, Success, Try}
import munit.Assertions.*

object Utils {
	enum MyMsg {
		case MyInt(n: Int)
		case MyStr(str: String)
	}

	object MyMsg {
		def apply(n: Int): MyMsg = MyInt(n)
		def apply(str: String): MyMsg = MyStr(str)
	}

	/** A user-defined tag - verifies that `ActorTag` is genuinely extensible. */
	case object Custom extends ActorTag("custom")

	/** A [[Logger]] for tests: collects the reported messages per level, so a test can assert
	  * on what was (or wasn't) reported. Use through `Logger.set(logger)` and always `Logger.reset()`
	  * at the end - the logger instance is JVM-global while it is set.
	  */
	class CapturingLogger extends Logger {
		private val msgs = scala.collection.mutable.ArrayBuffer.empty[String]
		private def add(level: String, msg: String): Unit = msgs.synchronized { msgs += s"$level $msg" }

		override def debug(msg: String): Unit = add("DEBUG", msg)
		override def info(msg: String): Unit = add("INFO", msg)
		override def warn(msg: String): Unit = add("WARN", msg)
		override def error(msg: String): Unit = add("ERROR", msg)
		override def error(msg: String, throwable: Throwable): Unit = add("ERROR", s"$msg: ${throwable.getMessage}")

		def all: List[String] = msgs.synchronized { msgs.toList }
		def errorsMentioning(id: String): Int = all.count(m => m.startsWith("ERROR") && m.contains(id))
	}

	/** An actor that captures the Ref delivered by AskForRefAsync in a system message. */
	class CapturingActor[Msg : ClassTag](sys: ActorSystem[Msg])(using ExecutionContext)
		extends ActorImpl[Msg, Int]("capturing", 0, Actor.defBeat, Set.empty, None, Some(sys)){
		val received = Signal[Ref[?]]()
		def receivedRef: Option[ActorRef[Msg]] = received.currentValue.flatMap(_.as[Msg])
		@volatile var receivedCount: Int = 0

		override protected def processSysEntry(msg: SysEntry): Unit = msg match {
			case (reply: Ref[?], p) =>
				received ! reply
				receivedCount += 1
				respond(p, Done)
			case other =>
				super.processSysEntry(other)
		}
	}
	
	def close(actors: Actor[?, ?] & Closeable *)(using ec: ExecutionContext, timeout: FiniteDuration = DefaultTimeout): Unit =
		actors.foreach { actor =>
			actor.close()
			waitFor(actor.isClosedSignal, true)
		}

	def create[Msg : ClassTag](pf: PF[Msg, Unit])(using ExecutionContext): Actor[Msg, Unit] & Closeable & Pausable =
		ActorBuilder[Msg]()
			.setBehaviorPF(pf)
			.build()

	def create[Msg : ClassTag](id: String)(pf: PF[Msg, Unit])(using ExecutionContext): Actor[Msg, Unit] & Closeable & Pausable =
		ActorBuilder[Msg]()
			.withId(id)
			.setBehaviorPF(pf)
			.build()

	def create[Msg : ClassTag, State : ClassTag](state: State, pf: PF[Msg, State])(using ExecutionContext): Actor[Msg, State] & Closeable & Pausable =
		ActorBuilder[Msg, State](state)
			.setBehaviorPF(pf)
			.build()

	def create[Msg : ClassTag, State : ClassTag](id: String, state: State, pf: PF[Msg, State])(using ExecutionContext): Actor[Msg, State] & Closeable & Pausable =
		ActorBuilder[Msg, State](state)
			.withId(id)
			.setBehaviorPF(pf)
			.build()


	def create[Msg : ClassTag](pf: PF[Msg, Unit], hbs: HeartBeatStrategy)(using ExecutionContext): Actor[Msg, Unit] & Closeable & Pausable =
		ActorBuilder[Msg, Unit](())
			.setBehaviorPF(pf)
			.withHeartbeat(hbs)
			.build()

	def create[Msg : ClassTag, State : ClassTag](state: State, pf: PF[Msg, State], onInit: MutableActor[Msg, State] => Unit)
	                                            (using ExecutionContext): Actor[Msg, State] & Closeable & Pausable = {
		val id = Behaviors.registerTF(onInit)
		ActorBuilder[Msg, State](state)
			.setBehaviorPF(pf)
			.addOnInit(id)
			.build()
	}

	def create[Msg : ClassTag](pf: PF[Msg, Unit], onInit: MutableActor[Msg, Unit] => Unit)(using ExecutionContext): Actor[Msg, Unit] & Closeable & Pausable = {
		val id = Behaviors.registerTF(onInit)
		ActorBuilder[Msg, Unit](())
			.setBehaviorPF(pf)
			.addOnInit(id)
			.build()
	}

	private def defPF[Msg, State]: PartialFunction[(Msg, MutableActor[Msg, State]), Option[Msg]] = {
		case (msg, _) => Some(msg)
	}

	/**
		* Creates a child actor of this system from the given builder, waits until the system registers it,
		* and returns it. This is the way to create actors which belong to the system: the system itself
		* has no state, so the child's state must be given explicitly in the builder.
		*
		* The builder's system is forced to this system. The registration goes through the system's own
		* message queue: an id already taken by another actor of this system fails the returned registration
		* with an `InvalidIdException`, and a duplicate registration attempt raises it here.
		*
		*
		* @param tags    The tags to register the child actor ref with - used by the `AskForRef` tag lookups.
		* @return The registered child.
		*/
	def sysChild[Msg : ClassTag, State: ClassTag](sys: ActorSystem[Msg],
	                                              id: String,
	                                              state: State,
	                                              pf: PF[Msg, State] = defPF[Msg, State],
	                                              tags: Set[ActorTag] = Set.empty)
	                        (using ExecutionContext): Actor[Msg, State] & Closeable & Pausable = {
		val actor = ActorBuilder[Msg, State](state).withId(id).setBehaviorPF(pf).withSystem(sys).build()
		resultCF(sys ? Register(LocalActorRef(actor), tags, asChild = true)) match {
			case Ref(ref) => assertEquals(ref.id, actor.id)
			case other => fail(s"Expected Ref(${actor.id}), got $other")
		}
		actor
	}

	def sysChild2[Msg: ClassTag, State: ClassTag](sys: ActorSystem[Msg],
	                                             id: String,
	                                             state: State,
	                                             pbehId: String = "",
	                                             tags: Set[ActorTag] = Set.empty)
	                                            (using ExecutionContext): Actor[Msg, State] & Closeable & Pausable = {
		val actor = ActorBuilder[Msg, State](state).withId(id).setBehaviorIf(pbehId.nonEmpty, pbehId).withSystem(sys).build()
		resultCF(sys ? Register(LocalActorRef(actor), tags, asChild = true)) match {
			case Ref(ref) => assertEquals(ref.id, actor.id)
			case other => fail(s"Expected Ref(${actor.id}), got $other")
		}
		actor
	}

	/** Looks up a direct child by id. Returns `None` if the id is unknown or the child's declared
		* message `ClassTag` differs from `M`'s. Use the protocol's root type, not a message subtype;
		* generic type arguments cannot be distinguished after erasure. */
	def getChild[Msg, M: ClassTag](actor: Actor[Msg, ?], childId: String)(using FiniteDuration): ActorRef[M] =
		tryResultCF(actor ? SystemMsg.askForChild[M](childId)) match {
			case Success(ref: Ref[?]) => ref.as[M].getOrElse(fail(s"The child with $childId exists, but there's a type mismatch"))
			case Success(other) => fail(s"Expecting a child (haha) but got $other")
			case Failure(ex) => fail(s"Exception thrown: ${ex.getMessage}")
		}

	/** Builds an actor with named behaviors; the last behavior in the list becomes the current behavior - the rest are reachable only by their ids. */
	def createWithBehaviors[Msg : ClassTag](behaviors: (String, PF[Msg, Unit])*)
	                            (using ExecutionContext): Actor[Msg, Unit] & Closeable & Pausable = {
		behaviors.foreach(beh => assert(Behaviors.registerPBeh(beh)))
		ActorBuilder[Msg]().setBehavior(behaviors.last._1).build()
	}

	def createWithBehaviors[Msg : ClassTag](sys: ActorSystem[Msg], id: String, behaviors: (String, PF[Msg, Int])*)
	                                       (using ExecutionContext): Actor[Msg, Int] & Closeable = {
		behaviors.foreach(beh => assert(Behaviors.registerPBeh(beh)))
		sysChild2(sys, id, 0, behaviors.last._1)
	}

	def newSystem[Msg : ClassTag](id: String)(using ExecutionContext): ActorSystem[Msg] & Closeable & Pausable =
			ActorSystem[Msg](id, Actor.defBeat)
		
	def close(actorRef: ActorRef[?]): Unit =
		tryResultCF(actorRef ? Close) match {
			case Success(Done) =>
			case Success(msg) => fail(s"closing ${actorRef.id} failed: $msg")
			case Failure(ex) => fail(ex.getMessage)
		}

	def newActor[Msg : ClassTag, State : ClassTag](sys: ActorSystem[Msg], id: String, defState: State, pf: PF[Msg, State])
	                                              (using ExecutionContext): Actor[Msg, State] & Closeable & Pausable =
		sysChild(sys, id, defState, pf)

	def newActor(sys: ActorSystem[String], id: String, pf: PF[String, Int])
	            (using ExecutionContext): Actor[String, Int] & Closeable & Pausable =
		sysChild(sys, id, 0, pf)

	def newActor(sys: ActorSystem[String], id: String)
	            (using ExecutionContext): Actor[String, Int] & Closeable & Pausable =
		sysChild(sys, id, 0)
	
	def awaitRef[Msg](sys: ActorSystem[Msg], id: String)(using timeout: FiniteDuration = 5.seconds): ActorRef[Msg] = {
		val start = System.currentTimeMillis()
		while (System.currentTimeMillis() - start < timeout.toMillis) {
			try {
				tryResultCF(sys ? AskForRef(id)) match {
					case Success(Ref(ref)) => return ref.asInstanceOf[ActorRef[Msg]]
					case Failure(InvalidIdException(`id`)) => Thread.sleep(50)
					case other => fail(s"Unexpected response: $other")
				}
			} catch {
				case _: TimeoutException => Thread.sleep(50)
			}
		}
		fail(s"Actor '$id' was not registered within ${timeout.toSeconds} seconds")
	}

	def awaitInvalid[Msg](sys: ActorSystem[String], id: String): Unit = {
		val start = System.currentTimeMillis()
		while (System.currentTimeMillis() - start < 5000) {
			try {
				tryResultCF[SystemMsg](sys ? AskForRef(id)) match {
					case Failure(InvalidIdException(`id`)) => return
					case Success(Ref(_))                   => Thread.sleep(50)
					case other                             => throw new AssertionError(s"Unexpected response: $other")
				}
			} catch {
				case _: TimeoutException => Thread.sleep(50)
			}
		}
		fail(s"Actor '$id' was still registered after 5 seconds")
	}
	/** Two cross-registered systems: each one holds the other in its `systems` map. */
	def crossRegistered(systemAId: String = "A", systemBId: String = "B")(using ExecutionContext):
	(ActorSystem[String] & Closeable & Pausable, ActorSystem[String] & Closeable & Pausable) = {
		val a = newSystem[String](systemAId)
		val b = newSystem[String](systemBId)
		awaitCF(a ? RegisterSystem(b.toRemote))
		awaitCF(b ? RegisterSystem(a.toRemote))
		(a, b)
	}

	/** Looks up an actor on a peer system and returns the (remote) ref. */
	def remoteRef(sys: ActorSystem[String], actorId: String, systemId: String): ActorRef[String] =
		tryResultCF(sys ? AskForRef(actorId, systemId)) match {
			case Success(Ref(ref)) => ref.asInstanceOf[ActorRef[String]]
			case other             => fail(s"Unexpected AskForRef response: $other")
		}
	
	def spawn[Msg](parent: Actor[Msg, ?])(data: SystemMsg.Spawn): ActorRef[Msg] =
		tryResultCF(parent ? data) match {
			case Success(Ref(child))                              => child.asInstanceOf[ActorRef[Msg]]
			case Failure(InvalidIdException(id)) if id == data.actorId => fail(s"Spawn with id $id was rejected as invalid")
			case other                                                 => fail(s"Unexpected spawn response: $other")
		}

	def spawn[Msg](parent: ActorRef[Msg])(data: SystemMsg.Spawn): ActorRef[Msg] =
		tryResultCF(parent ? data) match {
			case Success(Ref(child))                              => child.asInstanceOf[ActorRef[Msg]]
			case Failure(InvalidIdException(id)) if id == data.actorId => fail(s"Spawn with id $id was rejected as invalid")
			case other                                                 => fail(s"Unexpected spawn response: $other")
		}

	/** An actor built without a system and registered manually with the given tags. */
	def newTaggedActor(sys: ActorSystem[String], id: String, tags: ActorTag*)
	                  (using ExecutionContext): Actor[String, Int] & Closeable & Pausable = {
		val pbehId = Behaviors.registerPF[String, Int] { case (msg, _) => Some(s"$id: $msg") }
		val a = ActorBuilder[String, Int](0)
			.withId(id)
			.setBehavior(pbehId)
			.build()
		resultCF(sys ? Register(LocalActorRef(a), tags.toSet)) match {
			case Ref(ref) if ref.id == a.id => a
			case other => fail(s"registering '$id' with tags ${tags.map(_.name).mkString(",")} failed: $other")
		}
	}

	/** Looks up an actor by tags - all tags in the query must match. */
	def refByTags(sys: ActorSystem[String], tags: ActorTag*): ActorRef[String] =
		resultCF(sys ? AskForRef(tags = tags.toSet)) match {
			case Ref(ref) => ref.asInstanceOf[ActorRef[String]]
			case other => fail(s"Expected a Ref for tags ${tags.map(_.name).mkString(",")}, got $other")
		}

	/** Polls a tag query until an actor registered with the given tags is found -
		* registration is asynchronous with respect to actor creation. */
	def awaitRefByTags(sys: ActorSystem[String], tags: ActorTag*): ActorRef[String] = {
		val start = System.currentTimeMillis()
		while (System.currentTimeMillis() - start < 5000) {
			tryResultCF(sys ? AskForRef(tags = tags.toSet)) match {
				case Success(Ref(ref)) => return ref.asInstanceOf[ActorRef[String]]
				case Failure(_)        => Thread.sleep(50) // not registered (yet)
				case other             => fail(s"Unexpected AskForRef response: $other")
			}
		}
		fail(s"No actor with tags ${tags.map(_.name).mkString(",")} was registered within 5 seconds")
	}

	/** Looks up a system by id or by tags. */
	def systemRef(sys: ActorSystem[String], msg: SystemMsg): ActorRef[String] =
		resultCF(sys ? msg) match {
			case Ref(ref) => ref.asInstanceOf[ActorRef[String]]
			case other    => fail(s"Expected a Ref of a system, got $other")
		}

	/** Waits until the capturing actor receives a Ref. */
	def awaitCaptured[Msg](capturer: CapturingActor[Msg]): ActorRef[Msg] = {
		val start = System.currentTimeMillis()
		while (System.currentTimeMillis() - start < 5000) {
			capturer.receivedRef match {
				case Some(ref) => return ref
				case None      => Thread.sleep(50)
			}
		}
		fail("the sender actor did not receive the Ref within 5 seconds")
	}
}
