package io.github.makingthematrix.signals3.actors

import Actor.InvalidIdException
import io.github.makingthematrix.signals3.Behaviors.PF
import SystemMsg.*
import io.github.makingthematrix.signals3.{Behaviors, Closeable, Pausable}
import io.github.makingthematrix.signals3.Utils.*

import scala.concurrent.{ExecutionContext, TimeoutException}
import scala.reflect.ClassTag
import scala.concurrent.duration.FiniteDuration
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

	/** An actor that captures the Ref delivered by AskForRefAsync in a system message. */
	class CapturingActor[Msg](sys: ActorSystem[Msg, Int])(using ec: ExecutionContext, msgTag: ClassTag[Msg])
		extends ActorImpl[Msg, Int]("capturing", 0, Actor.defBeat, Set.empty, None, Some(sys)){
		@volatile var receivedRef: Option[ActorRef[Msg]] = None
		@volatile var receivedCount: Int = 0

		override protected def processSysEntry(msg: SysEntry): Unit = msg match {
			case (Ref(ref), p) =>
				receivedRef = Some(ref.asInstanceOf[ActorRef[Msg]])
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

	def create[Msg](pf: PF[Msg, Unit])(using ec: ExecutionContext, msgTag: ClassTag[Msg]): Actor[Msg, Unit] & Closeable & Pausable =
		ActorBuilder[Msg]()
			.setBehaviorPF(pf)
			.build()

	def create[Msg](id: String)(pf: PF[Msg, Unit])(using ec: ExecutionContext, msgTag: ClassTag[Msg]): Actor[Msg, Unit] & Closeable & Pausable =
		ActorBuilder[Msg]()
			.withId(id)
			.setBehaviorPF(pf)
			.build()

	def create[Msg, State](state: State, pf: PF[Msg, State])
	                      (using ec: ExecutionContext, msgTag: ClassTag[Msg], stateTag: ClassTag[State]): Actor[Msg, State] & Closeable & Pausable =
		ActorBuilder[Msg, State](state)
			.setBehaviorPF(pf)
			.build()

	def create[Msg, State](id: String, state: State, pf: PF[Msg, State])
	                      (using ec: ExecutionContext, msgTag: ClassTag[Msg], stateTag: ClassTag[State]): Actor[Msg, State] & Closeable & Pausable =
		ActorBuilder[Msg, State](state)
			.withId(id)
			.setBehaviorPF(pf)
			.build()


	def create[Msg](pf: PF[Msg, Unit], hbs: HeartBeatStrategy)
	               (using ec: ExecutionContext, msgTag: ClassTag[Msg]): Actor[Msg, Unit] & Closeable & Pausable =
		ActorBuilder[Msg, Unit](())
			.setBehaviorPF(pf)
			.withHeartbeat(hbs)
			.build()

	def create[Msg, State](state: State, pf: PF[Msg, State], onInit: MutableActor[Msg, State] => Unit)
	                      (using ec: ExecutionContext, msgTag: ClassTag[Msg], stateTag: ClassTag[State]): Actor[Msg, State] & Closeable & Pausable = {
		val id = Behaviors.registerTF(onInit)
		ActorBuilder[Msg, State](state)
			.setBehaviorPF(pf)
			.addOnInit(id)
			.build()
	}

	def create[Msg](pf: PF[Msg, Unit], onInit: MutableActor[Msg, Unit] => Unit)
	               (using ec: ExecutionContext, msgTag: ClassTag[Msg]): Actor[Msg, Unit] & Closeable & Pausable = {
		val id = Behaviors.registerTF(onInit)
		ActorBuilder[Msg, Unit](())
			.setBehaviorPF(pf)
			.addOnInit(id)
			.build()
	}

	/** Builds an actor with named behaviors; the last behavior in the list becomes the current behavior - the rest are reachable only by their ids. */
	def createWithBehaviors[Msg](behaviors: (String, PF[Msg, Unit])*)
	                            (using ec: ExecutionContext, msgTag: ClassTag[Msg]): Actor[Msg, Unit] & Closeable & Pausable = {
		behaviors.foreach(beh => assert(Behaviors.registerPBeh(beh)))
		ActorBuilder[Msg]().setBehavior(behaviors.last._1).build()
	}

	def createWithBehaviors[Msg](sys: ActorSystem[Msg, Int], id: String, behaviors: (String, PF[Msg, Int])*)
	                            (using ec: ExecutionContext, msgTag: ClassTag[Msg]): Actor[Msg, Int] & Closeable = {
		behaviors.foreach(beh => assert(Behaviors.registerPBeh(beh)))
		ActorBuilder[Msg, Int](0).withId(id).withSystem(sys).setBehavior(behaviors.last._1).build()
	}

def newSystem[Msg](id: String)(using ec: ExecutionContext, msgTag: ClassTag[Msg]): ActorSystem[Msg, Int] & Closeable & Pausable =
		ActorSystem[Msg, Int](id, 0, Actor.defBeat)
	
	def close(actorRef: ActorRef[?]): Unit =
		tryResultCF(actorRef ? Close) match {
			case Success(Done) =>
			case Success(msg) => fail(s"closing ${actorRef.id} failed: $msg")
			case Failure(ex) => fail(ex.getMessage)
		}

	def newActor[Msg, State](sys: ActorSystem[Msg, ?], id: String, defState: State, pf: PF[Msg, State])
	            (using ec: ExecutionContext, msgTag: ClassTag[Msg], stateTag: ClassTag[State]): Actor[Msg, State] & Closeable & Pausable = {
		val pbehId = Behaviors.registerPF(pf)
		ActorBuilder[Msg, State](defState).withId(id).setBehavior(pbehId).withSystem(sys).build()
	}
	def newActor(sys: ActorSystem[String, ?], id: String, pf: PF[String, Int])
	            (using ExecutionContext): Actor[String, Int] & Closeable & Pausable = {
		val pbehId = Behaviors.registerPF(pf)
		ActorBuilder[String, Int](0).withId(id).setBehavior(pbehId).withSystem(sys).build()
	}
	
	def awaitRef[Msg](sys: ActorSystem[Msg, ?], id: String): ActorRef[Msg] = {
		val start = System.currentTimeMillis()
		while (System.currentTimeMillis() - start < 5000) {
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
		fail(s"Actor '$id' was not registered within 5 seconds")
	}

	def awaitInvalid[Msg](sys: ActorSystem[String, ?], id: String): Unit = {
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
	(ActorSystem[String, Int] & Closeable & Pausable, ActorSystem[String, Int] & Closeable & Pausable) = {
		val a = newSystem[String](systemAId)
		val b = newSystem[String](systemBId)
		awaitCF(a ? RegisterSystem(b.toRemote))
		awaitCF(b ? RegisterSystem(a.toRemote))
		(a, b)
	}

	/** Looks up an actor on a peer system and returns the (remote) ref. */
	def remoteRef(sys: ActorSystem[String, Int], actorId: String, systemId: String): ActorRef[String] =
		tryResultCF(sys ? AskForRef(actorId, systemId)) match {
			case Success(Ref(ref)) => ref.asInstanceOf[ActorRef[String]]
			case other             => fail(s"Unexpected AskForRef response: $other")
		}
	
	def spawn[Msg, State](parent: Actor[Msg, ?])(data: SystemMsg.Spawn[State]): ActorRef[Msg] =
		tryResultCF(parent ? data) match {
			case Success(NewChild(child))                              => child.asInstanceOf[ActorRef[Msg]]
			case Failure(InvalidIdException(id)) if id == data.actorId => fail(s"Spawn with id $id was rejected as invalid")
			case other                                                 => fail(s"Unexpected spawn response: $other")
		}

	def spawn[Msg, State](parent: ActorRef[Msg])(data: SystemMsg.Spawn[State]): ActorRef[Msg] =
		tryResultCF(parent ? data) match {
			case Success(NewChild(child))                              => child.asInstanceOf[ActorRef[Msg]]
			case Failure(InvalidIdException(id)) if id == data.actorId => fail(s"Spawn with id $id was rejected as invalid")
			case other                                                 => fail(s"Unexpected spawn response: $other")
		}

	/** An actor built without a system and registered manually with the given tags. */
	def newTaggedActor(sys: ActorSystem[String, Int], id: String, tags: ActorTag*)
	                  (using ExecutionContext): Actor[String, Int] & Closeable & Pausable = {
		val pbehId = Behaviors.registerPF[String, Int] { case (msg, _) => Some(s"$id: $msg") }
		val a = ActorBuilder[String, Int](0)
			.withId(id)
			.setBehavior(pbehId)
			.build()
		resultCF(sys ? Register(a, tags.toSet)) match {
			case Ref(_) => a
			case other => fail(s"registering '$id' with tags ${tags.map(_.name).mkString(",")} failed: $other")
		}
	}

	/** Looks up an actor by tags - all tags in the query must match. */
	def refByTags(sys: ActorSystem[String, Int], tags: ActorTag*): ActorRef[String] =
		resultCF(sys ? AskForRef(tags = tags.toSet)) match {
			case Ref(ref) => ref.asInstanceOf[ActorRef[String]]
			case other => fail(s"Expected a Ref for tags ${tags.map(_.name).mkString(",")}, got $other")
		}

	/** Polls a tag query until an actor registered with the given tags is found -
		* registration is asynchronous with respect to actor creation. */
	def awaitRefByTags(sys: ActorSystem[String, Int], tags: ActorTag*): ActorRef[String] = {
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
	def systemRef(sys: ActorSystem[String, Int], msg: SystemMsg): ActorRef[String] =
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
