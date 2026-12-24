package io.github.makingthematrix.signals3.actors

import io.github.makingthematrix.signals3.Threading.defaultContext
import io.github.makingthematrix.signals3.Utils.{expectFailureCF, expectSuccessCF, result, resultCF, waitFor}
import io.github.makingthematrix.signals3.{Behaviors, DispatchQueue, Logger, Signal}
import munit.FunSuite

import scala.concurrent.{ExecutionContext, Promise}
import scala.concurrent.duration.*
import scala.reflect.classTag
import ActorId.*

class DifferentMessageTypesSpec extends FunSuite {
	import AnyActorRef.*
	import SystemMsg.{AskForRef, AskForRefAsync, Done, Ref, Requeue, Spawn, WrappedMsg}

	private given FiniteDuration = 5.seconds

	private enum ParentMsg {
		case SendTo(id: ActorId)
		case FindPeer(id: ActorId)
		case Found, Missing

		override def toString: String = this match {
			case SendTo(id) => s"sendto:$id"
			case FindPeer(id) => s"findpeer:$id"
			case Found => "found"
			case Missing => "missing"
		}
	}

	import ParentMsg.*

	private given Serializer[ParentMsg] = new Serializer[ParentMsg]{
		override def serialize(t: ParentMsg): String = t.toString

		override def deserialize(s: String): Option[ParentMsg] = {
			val arr = s.split(':')
			arr(0) match {
				case "sendto" => Some(SendTo(arr(1).act))
				case "findpeer" => Some(FindPeer(arr(1).act))
				case "found" => Some(Found)
				case "missing" => Some(Missing)
				case _ => None
			}
		}
	}

	private sealed trait ChildMsg
	private case class Note(text: String) extends ChildMsg

	private given Serializer[ChildMsg] = new Serializer[ChildMsg] {
		override def serialize(t: ChildMsg): String = t.asInstanceOf[Note].text
		override def deserialize(s: String): Option[ChildMsg] = Some(Note(s))
	}

	private def refReply(msg: SystemMsg): Ref[?] = msg match {
		case r: Ref[?] => r
		case other => fail(s"Expected Ref, got $other")
	}

	given Serializer[CharSequence] = new Serializer[CharSequence] {
		override def serialize(t: CharSequence): String = t.toString
		override def deserialize(s: String): Option[CharSequence] = Some(s.asInstanceOf[CharSequence])
	}

	test("an erased registry entry preserves the reference and its declared tag in a Ref reply") {
		val actor = Utils.create[CharSequence]("dmt-entry".act) { case (msg, _) => Some(msg) }
		val ref = LocalActorRef(actor)
		val entry = AnyActorRef(ref)
		assertEquals(entry.id, actor.id)
		assert(entry.as[CharSequence].contains(ref))
		assert(entry.as[String].isEmpty)
		val reply = entry.toRef
		assert(reply.as[CharSequence].contains(ref))
		assert(reply.as[Any].isEmpty)

		actor.close()
	}

	test("a parent can register a child of another message type") {
		val parent = Utils.create[ParentMsg]("parent".act) { case (msg, _) => Some(msg) }
		val child  = Utils.create[ChildMsg]("child".act) { case (msg, _) => Some(msg) }

		val reg = SystemMsg.registerAsChild[ChildMsg](child)
		resultCF(parent ? reg) match {
			case ref: Ref[?] => ref
			case other => fail(s"Expected a ref, got $other")
		}
		assert(Utils.getChild[ParentMsg, ChildMsg](parent, child.id) == reg.ref)
		expectFailureCF(parent ? SystemMsg.askForChild[ChildMsg]("missing".act), Actor.InvalidIdException("missing".act))
		val mismatch = intercept[Actor.UnhandledMsgException] { resultCF(parent ? SystemMsg.askForChild[Note](child.id)) }
		assert(mismatch.msg.contains(child.id.str))
		assert(mismatch.msg.contains(classTag[ChildMsg].toString))
		assert(mismatch.msg.contains(classTag[Note].toString))
		parent.close()
	}

	test("a parent can register, look up, send to, and close a child of another message type") {
		given FiniteDuration = 5.seconds
		import ParentMsg.*
		val received = Signal("")

		val parent = Utils.create[ParentMsg]("parent".act) {
			case (SendTo(id), actor) =>
				actor.getChild[ChildMsg](id) match {
					case Some(ref) => ref ! Note("from parent"); Some(Found)
					case None      => Some(Missing)
				}
		}
		val child = Utils.create[ChildMsg]("child".act) { case (n@Note(text), _) => received ! text; Some(n) }
		val reg = SystemMsg.registerAsChild[ChildMsg](child)
		val ref = resultCF(parent ? reg) match {
			case r: Ref[?] =>
				r.as[ChildMsg].getOrElse(fail(s"mismatched type, expected ChildMsg, got ${r.msgTag}"))
			case other =>
				fail(s"Expected Ref, got $other")
		}

		expectSuccessCF(ref ? Note("direct"), Note("direct"))
		expectFailureCF(parent ? reg, Actor.InvalidIdException(child.id))
		expectSuccessCF(parent ? SendTo("unknown".act), Missing)
		expectSuccessCF(parent ? SendTo(child.id), Found)
		assert(waitFor(received, "from parent"))

		val isClosedSignal = child.isClosedSignal
		parent.close()
		assert(waitFor(isClosedSignal, true))
	}

	test("a spawned child is found under the parent's message type") {
		import ParentMsg.*
		val parent = Utils.create[ParentMsg]("dmt-spawner".act) {
			case (FindPeer(id), actor) =>
				if (actor.getChild[ParentMsg](id).isDefined) Some(Found) else Some(Missing)
		}

		val id = "dmt-spawned".act
		resultCF(parent ? Spawn(actorId = id)) match {
			case r: Ref[?] => assert(r.as[ParentMsg].exists(_.id == id))
			case other => fail(s"Expected Ref, got $other")
		}
		expectSuccessCF(parent ? FindPeer(id), Found)
		parent.close()
	}

	test("system registration and discovery preserve the registered protocol and discovery tags") {
		val sys = Utils.newSystem[String]("dmt-discovery".act)
		val received = Signal("")
		val actor = Utils.create[ChildMsg]("dmt-logger".act) { case (n @ Note(text), _) => received ! text; Some(n) }
		val reg = SystemMsg.register(actor, Set(ActorTag.Log))
		val registered = refReply(resultCF(sys ? reg))
		assert(registered.as[ChildMsg].contains(reg.ref))
		assert(registered.as[String].isEmpty)
		val byId = refReply(resultCF(sys ? AskForRef(actor.id)))
		assert(byId.as[ChildMsg].contains(reg.ref))
		val byTag = refReply(resultCF(sys ? AskForRef(tags = Set(ActorTag.Log))))
		val typed = byTag.as[ChildMsg].getOrElse(fail("Lost the registered child protocol"))
		typed ! Note("tell")
		assert(waitFor(received, "tell"))
		expectSuccessCF(typed ? Note("ask"), Note("ask"))
		assert(refReply(resultCF(sys ? AskForRef(sys.id))).as[String].exists(_.id == sys.id))

		val capturer = new Utils.CapturingBaseActor(sys)
		capturer.initialize()
		expectSuccessCF(sys ? AskForRefAsync(capturer, tags = Set(ActorTag.Log)), Done)
		assert(result(capturer.received.head).as[ChildMsg].contains(reg.ref))

		val impostor = Utils.create[String](actor.id) { case (msg, _) => Some(msg) }
		expectFailureCF(sys ? SystemMsg.registerAsChild(impostor), Actor.InvalidIdException(actor.id))
		val upgraded = refReply(resultCF(sys ? SystemMsg.register(actor, Set(ActorTag.Stats), asChild = true)))
		assert(upgraded.as[ChildMsg].contains(reg.ref))
		assert(refReply(resultCF(sys ? AskForRef(tags = Set(ActorTag.Log, ActorTag.Stats)))).as[ChildMsg].contains(reg.ref))
		val closed = actor.isClosedSignal
		capturer.close()
		sys.close()
		assert(waitFor(closed, true))
		assert(!impostor.isClosed)
		impostor.close()
	}

	test("local routing rejects unequal declared tags even when the actor accepts Any") {
		given Serializer[Any] = Serializer.noSerializer[Any]
		val sys = Utils.newSystem[String]("dmt-routing".act)
		val deliveries = Signal(0)
		val actor = Utils.create[Any]("dmt-any".act) { case (msg, _) => deliveries.mutate(_ + 1); Some(msg) }
		val reply = refReply(resultCF(sys ? SystemMsg.registerAsChild(actor)))
		val path = ActorPath.Local(actor.id)
		val logger = new Utils.CapturingLogger
		Logger.set(logger)
		sys.tell("wrong", path)
		Logger.reset()
		assertEquals(logger.errorsMentioning(actor.id), 1)
		val expected = Actor.UnhandledMsgException(mismatch(actor.id, classTag[Any], "wrong"))
		Seq(path, ActorPath.Remote(ActorId.Empty, actor.id), ActorPath.Remote(sys.id, actor.id)).foreach { local =>
			expectFailureCF(sys.ask("wrong", local), expected)
		}
		// System messages are not subject to the regular protocol check.
		expectSuccessCF(sys.ask(SystemMsg.Pause, path), Done)
		expectSuccessCF(sys.ask(SystemMsg.Unpause, path), Done)
		val typed = reply.as[Any].getOrElse(fail("Expected an Any ref"))
		expectSuccessCF(typed.ask("right"), "right")
		assertEquals(deliveries.currentValue, Some(1))
		sys.close()
	}

	test("Requeue uses the sender's declared protocol and acknowledges forwarding") {
		val sys = Utils.newSystem[String]("dmt-requeue".act)
		val received = Signal("")
		val actor = Utils.create[ChildMsg]("dmt-notes".act) { case (n @ Note(text), _) => received ! text; Some(n) }
		refReply(resultCF(sys ? SystemMsg.registerAsChild(actor)))
		val note = Note("requeued")
		expectFailureCF(sys ? Requeue(actor.id, note), Actor.UnhandledMsgException(mismatch(actor.id, classTag[ChildMsg], note)))
		expectSuccessCF(sys ? Requeue[ChildMsg](actor.id, note), Done)
		assert(waitFor(received, note.text))
		expectFailureCF(sys ? Requeue[ChildMsg]("dmt-absent".act, note), Actor.InvalidIdException(ActorId("dmt-absent")))

		val gotEnum = Signal(false)
		val peer = Utils.create[ParentMsg]("dmt-enum".act) { case (msg, _) => gotEnum ! (msg == ParentMsg.Found); Some(msg) }
		refReply(resultCF(sys ? SystemMsg.registerAsChild(peer)))
		expectSuccessCF(sys ? Requeue(peer.id, ParentMsg.Found), Done)
		assert(waitFor(gotEnum, true))
		sys.close()
	}

	test("wrapped messages are checked at the receiver and replies carry its declared protocol") {
		val (local, remote) = Utils.crossRegistered("dmt-wrap-source".act, "dmt-wrap-destination".act)
		val seen = Signal(Vector.empty[String])
		val receiver = Utils.create[ChildMsg]("dmt-wrap-notes".act) { case (Note(text), _) =>
			seen.mutate(_ :+ text)
			Some(Note(s"reply: $text"))
		}
		refReply(resultCF(remote ? SystemMsg.registerAsChild(receiver)))

		val path = ActorPath.Remote(remote.id, receiver.id)
		val str: String = "wrong declared type"

		expectFailureCF(
			local.inquire("wrong declared type", path),
			Actor.UnhandledMsgException(mismatch(receiver.id, classTag[ChildMsg], str))
		)

		local.inform[ChildMsg](Note("tell"), path)
		assert(waitFor(seen, Vector("tell")))

		assertEquals(resultCF(local.inquire[ChildMsg](Note("ask"), path)), Note("reply: ask"))
		assertEquals(seen.currentValue, Some(Vector("tell", "ask")))

		Utils.close(local, remote)
	}

	test("wrapped asks wait in a paused actor's regular queue and propagate failures") {
		val seen = Signal(0)
		val error = new IllegalArgumentException("dmt-wrap-failure")
		val receiver = ActorBuilder[ChildMsg]().withId("dmt-wrap-paused".act).withSerialDispatch().setBehaviorPF {
			case (Note("fail"), _) => throw error
			case (n, _) => seen.mutate(_ + 1); Some(n)
		}.build()
		val msg = WrappedMsg[ChildMsg](Note("held"))
		expectSuccessCF(receiver ? SystemMsg.Pause, Done)
		val held = receiver ? msg
		// This later system message is a barrier on the receiver's serial dispatch queue.
		expectSuccessCF(receiver ? SystemMsg.Pause, Done)
		assert(!held.future.isCompleted)
		assertEquals(seen.currentValue, Some(0))
		expectSuccessCF(receiver ? SystemMsg.Unpause, Done)
		expectSuccessCF(held, msg)
		expectFailureCF(receiver ? WrappedMsg[ChildMsg](Note("fail")), error)
		expectSuccessCF(receiver ? SystemMsg.Pause, Done)
		expectSuccessCF(receiver ? SystemMsg.Close, Done)
	}

	test("a wrapped ask to a missing actor never falls back to the system's behavior") {
		val sys = Utils.newSystem[String]("dmt-wrap-self".act)
		val behavior = Behaviors.registerPF[String, Unit] { case (s, _) => Some(s"system: $s") }
		expectSuccessCF(sys ? SystemMsg.SetBehavior(behavior), Done)
		val message = WrappedMsg("hello")
		val missing = "dmt-wrap-unknown".act
		for (path <- Seq(ActorPath.Local(missing), ActorPath.Remote(ActorId.Empty, missing), ActorPath.Remote(sys.id, missing))) {
			expectFailureCF(sys.ask(message, path), Actor.InvalidIdException(missing))
		}
		expectSuccessCF(sys.ask(message, ActorPath.Local(sys.id)), WrappedMsg("system: hello"))
		expectSuccessCF(sys.ask(SystemMsg.Pause, ActorPath.Local(missing)), Done)
		sys.close()
	}

	test("a wrapped tell is retried when the target registers after the send") {
		val sys = Utils.newSystem[String]("dmt-wrap-requeue".act)
		val seen = Signal("")
		val receiver = Utils.create[ChildMsg]("dmt-wrap-late".act) { case (Note(text), _) => seen ! text; None }
		sys.tell(WrappedMsg[ChildMsg](Note("late")), ActorPath.Local(receiver.id))
		refReply(resultCF(sys ? SystemMsg.registerAsChild(receiver)))
		assert(waitFor(seen, "late"))
		sys.close()
	}

	// A query submitted after build/close observes the preceding lifecycle notification in FIFO order.
	private def serialSystem(id: ActorId): ActorSystem[String] = {
		given ExecutionContext = DispatchQueue(DispatchQueue.Serial, defaultContext)
		Utils.newSystem[String](id)
	}

	test("a differently typed actor registers by tag and notifies both owners on close") {
		val sys = serialSystem("dmt-owners".act)
		val parent = ActorBuilder[String]().withSerialDispatch().build()
		val builder = ActorBuilder[ChildMsg]().withId("dmt-owned".act).withParent(parent).withSystem(sys).addTag(ActorTag.Log)
			.setBehaviorPF { case (n, _) => Some(n) }
		val child = builder.build()
		val found = refReply(resultCF(sys ? AskForRef(tags = Set(ActorTag.Log))))
		val ref = found.as[ChildMsg].getOrElse(fail("Expected the child's declared protocol"))
		assertEquals(ref.id, child.id)
		expectSuccessCF(ref ? Note("found"), Note("found"))
		assert(refReply(resultCF(parent ? SystemMsg.registerAsChild(child))).as[ChildMsg].nonEmpty)
		expectSuccessCF(child ? SystemMsg.Close, Done)
		expectFailureCF(sys ? AskForRef(child.id), Actor.InvalidIdException(child.id))
		expectFailureCF(parent ? SystemMsg.askForChild[ChildMsg](child.id), Actor.InvalidIdException(child.id))
		val replacement = builder.build()
		assert(refReply(resultCF(parent ? SystemMsg.registerAsChild(replacement))).as[ChildMsg].nonEmpty)
		parent.close()
		sys.close()
	}

	test("spawn inherits the parent's protocol in a differently typed system") {
		val sys = serialSystem("dmt-spawn-owner".act)
		val parent = ActorBuilder[ChildMsg]().withSystem(sys).setBehaviorPF { case (n, _) => Some(n) }.build()
		val id = "dmt-inherited".act
		assert(refReply(resultCF(parent ? Spawn(actorId = id))).as[ChildMsg].nonEmpty)
		val entry = refReply(resultCF(sys ? AskForRef(id)))
		assert(entry.as[String].isEmpty)
		expectSuccessCF(entry.as[ChildMsg].getOrElse(fail("Spawn lost the parent protocol")) ? Note("spawn"), Note("spawn"))
		parent.close()
		sys.close()
	}

	test("a behavior routes true/false tells and asks through a differently typed system") {
		for (remote <- List(false, true)) {
			val sys = serialSystem("dmt-route-source".act)
			val owner = if (remote) serialSystem("dmt-route-dest".act) else sys
			if (remote) expectSuccessCF(sys ? SystemMsg.RegisterSystem(owner.toRemote), Done)
			val told = Signal(false)
			val receiver = ActorBuilder[ChildMsg]().withSystem(owner).setBehaviorPF {
				case (Note("tell"), _) => told ! true; None
				case (Note(text), _)   => Some(Note(s"reply: $text"))
			}.build()
			assert(refReply(resultCF(owner ? AskForRef(receiver.id))).as[ChildMsg].nonEmpty)
			val path = if (remote) ActorPath.Remote(owner.id, receiver.id) else ActorPath.Local(receiver.id)
			val reply = Promise[ChildMsg]()
			val sender = ActorBuilder[ChildMsg]().withSystem(sys).setBehaviorPF { case (n, actor) =>
				actor.tell(Note("tell"), path)
				reply.completeWith(actor.ask(n, path).future)
				None
			}.build()
			sender ! Note("ask")
			assertEquals(result(reply.future), Note("reply: ask"))
			assert(waitFor(told, true))
			val wrong = Note("wrong protocol")
			expectFailureCF(sender.ask(wrong, ActorPath.Local(sys.id)), Actor.UnhandledMsgException(mismatch(sys.id, classTag[String], wrong)))
			sender.close()
			receiver.close()
			sys.close()
			if (remote) owner.close()
		}
	}

	test("a path ask rejects an unwrapped reply or a reply tagged with a narrower protocol") {
		val sys = serialSystem("dmt-reply-tags".act)
		val wrongTag = WrappedMsg[Note](Note("reply"))
		val peer = new BaseActor[ChildMsg, Unit]("dmt-bad-replies".act, (), system = Some(sys)) {
			override protected def processSysEntry(entry: SysEntry): Unit = entry match {
				case (w: WrappedMsg[?], p) => respond(p, if (w.msg == Note("bare")) Done else wrongTag)
				case _ => super.processSysEntry(entry)
			}
		}
		assert(peer.initialize())
		assert(refReply(resultCF(sys ? AskForRef(peer.id))).as[ChildMsg].nonEmpty)
		val sender = ActorBuilder[ChildMsg]().withSystem(sys).build()
		val path = ActorPath.Local(peer.id)
		expectFailureCF(sender.ask(Note("bare"), path), Actor.UnhandledMsgException(Done.toString))
		expectFailureCF(sender.ask(Note("narrow"), path), Actor.UnhandledMsgException(wrongTag.toString))
		sender.close()
		peer.close()
		sys.close()
	}

	test("ordinary actors address themselves with Local(empty) and forward other system messages by path") {
		val isolated = Utils.create[String]("dmt-isolated".act) { case (s, _) => Some(s) }
		val direct = ActorPath.Direct
		isolated.tell(SystemMsg.Pause, direct)
		assert(waitFor(isolated.isPausedSignal, true))
		expectSuccessCF(isolated.ask(SystemMsg.Unpause, direct), Done)
		val path = ActorPath.Local("dmt-path-target".act)
		expectFailureCF(isolated.ask(SystemMsg.Pause, path), Actor.WrongPathException(path))
		isolated.close()

		val sys = serialSystem("dmt-path-owner".act)
		val target = ActorBuilder[ChildMsg]().withId(path.actorId).withSystem(sys).build()
		assert(refReply(resultCF(sys ? AskForRef(target.id))).as[ChildMsg].nonEmpty)
		val sender = ActorBuilder[ChildMsg]().withSystem(sys).build()
		sender.tell(SystemMsg.Pause, path)
		assert(waitFor(target.isPausedSignal, true))
		expectSuccessCF(sender.ask(SystemMsg.Unpause, path), Done)
		assert(!target.isPaused)
		Utils.close(sender, target, sys)
	}

	test("an Int system routes by its declared primitive tag") {
		val sys = Utils.newSystem[Int]("dmt-primitive".act)
		val actor = Utils.create[Int]("dmt-increment".act) { case (n, _) => Some(n + 1) }
		refReply(resultCF(sys ? SystemMsg.registerAsChild(actor)))
		expectSuccessCF(sys.ask(41, ActorPath.Local(actor.id)), 42)
		sys.close()
	}
}
