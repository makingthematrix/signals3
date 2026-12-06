package io.github.makingthematrix.signals3.actors

import io.github.makingthematrix.signals3.Threading.defaultContext
import io.github.makingthematrix.signals3.Utils.{expectFailureCF, expectSuccessCF, result, resultCF, waitFor}
import io.github.makingthematrix.signals3.{Logger, Signal}
import munit.FunSuite

import scala.concurrent.duration.*
import scala.reflect.classTag

class DifferentMessageTypesSpec extends FunSuite {
	import AnyActorRef.*
	import SystemMsg.{AskForRef, AskForRefAsync, Done, Ref, Requeue, Spawn}

	private given FiniteDuration = 5.seconds

	private enum ParentMsg {
		case SendTo(id: String)
		case FindPeer(id: String)
		case Found, Missing
	}
	private sealed trait ChildMsg
	private case class Note(text: String) extends ChildMsg

	private def refReply(msg: SystemMsg): Ref[?] = msg match {
		case r: Ref[?] => r
		case other => fail(s"Expected Ref, got $other")
	}

	test("an erased registry entry preserves the reference and its declared tag in a Ref reply") {
		val actor = Utils.create[CharSequence]("dmt-entry") { case (msg, _) => Some(msg) }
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
		val parent = Utils.create[ParentMsg]("parent") { case (msg, _) => Some(msg) }
		val child  = Utils.create[ChildMsg]("child") { case (msg, _) => Some(msg) }

		val reg = SystemMsg.registerAsChild[ChildMsg](child)
		resultCF(parent ? reg) match {
			case ref: Ref[?] => ref
			case other => fail(s"Expected a ref, got $other")
		}
		assert(Utils.getChild[ParentMsg, ChildMsg](parent, child.id) == reg.ref)
		expectFailureCF(parent ? SystemMsg.askForChild[ChildMsg]("missing"), Actor.InvalidIdException("missing"))
		val mismatch = intercept[Actor.UnhandledMsgException] { resultCF(parent ? SystemMsg.askForChild[Note](child.id)) }
		assert(mismatch.msg.contains(child.id))
		assert(mismatch.msg.contains(classTag[ChildMsg].toString))
		assert(mismatch.msg.contains(classTag[Note].toString))
		parent.close()
	}

	test("a parent can register, look up, send to, and close a child of another message type") {
		given FiniteDuration = 5.seconds
		import ParentMsg.*
		val received = Signal("")

		val parent = Utils.create[ParentMsg]("parent") {
			case (SendTo(id), actor) =>
				actor.getChild[ChildMsg](id) match {
					case Some(ref) => ref ! Note("from parent"); Some(Found)
					case None      => Some(Missing)
				}
		}
		val child = Utils.create[ChildMsg]("child") { case (n@Note(text), _) => received ! text; Some(n) }
		val reg = SystemMsg.registerAsChild[ChildMsg](child)
		val ref = resultCF(parent ? reg) match {
			case r: Ref[?] =>
				r.as[ChildMsg].getOrElse(fail(s"mismatched type, expected ChildMsg, got ${r.msgTag}"))
			case other =>
				fail(s"Expected Ref, got $other")
		}

		expectSuccessCF(ref ? Note("direct"), Note("direct"))
		expectFailureCF(parent ? reg, Actor.InvalidIdException(child.id))
		expectSuccessCF(parent ? SendTo("unknown"), Missing)
		expectSuccessCF(parent ? SendTo(child.id), Found)
		assert(waitFor(received, "from parent"))

		val isClosedSignal = child.isClosedSignal
		parent.close()
		assert(waitFor(isClosedSignal, true))
	}

	test("a spawned child is found under the parent's message type") {
		import ParentMsg.*
		val parent = Utils.create[ParentMsg]("dmt-spawner") {
			case (FindPeer(id), actor) =>
				if (actor.getChild[ParentMsg](id).isDefined) Some(Found) else Some(Missing)
		}

		val id = "dmt-spawned"
		resultCF(parent ? Spawn(actorId = id)) match {
			case r: Ref[?] => assert(r.as[ParentMsg].exists(_.id == id))
			case other => fail(s"Expected Ref, got $other")
		}
		expectSuccessCF(parent ? FindPeer(id), Found)
		parent.close()
	}

	test("system registration and discovery preserve the registered protocol and discovery tags") {
		val sys = Utils.newSystem[String]("dmt-discovery")
		val received = Signal("")
		val actor = Utils.create[ChildMsg]("dmt-logger") { case (n @ Note(text), _) => received ! text; Some(n) }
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

		val capturer = new Utils.CapturingActor(sys)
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
		val sys = Utils.newSystem[String]("dmt-routing")
		val deliveries = Signal(0)
		val actor = Utils.create[Any]("dmt-any") { case (msg, _) => deliveries.mutate(_ + 1); Some(msg) }
		val reply = refReply(resultCF(sys ? SystemMsg.registerAsChild(actor)))
		val path = ActorPath.Local(actor.id)
		val logger = new Utils.CapturingLogger
		Logger.set(logger)
		sys.tell("wrong", path)
		Logger.reset()
		assertEquals(logger.errorsMentioning(actor.id), 1)
		val expected = Actor.UnhandledMsgException(mismatch(actor.id, classTag[Any], "wrong"))
		Seq(path, ActorPath.Remote("", actor.id), ActorPath.Remote(sys.id, actor.id)).foreach { local =>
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
		val sys = Utils.newSystem[String]("dmt-requeue")
		val received = Signal("")
		val actor = Utils.create[ChildMsg]("dmt-notes") { case (n @ Note(text), _) => received ! text; Some(n) }
		refReply(resultCF(sys ? SystemMsg.registerAsChild(actor)))
		val note = Note("requeued")
		expectFailureCF(sys ? Requeue(actor.id, note), Actor.UnhandledMsgException(mismatch(actor.id, classTag[ChildMsg], note)))
		expectSuccessCF(sys ? Requeue[ChildMsg](actor.id, note), Done)
		assert(waitFor(received, note.text))
		expectFailureCF(sys ? Requeue[ChildMsg]("dmt-absent", note), Actor.InvalidIdException("dmt-absent"))

		val gotEnum = Signal(false)
		val peer = Utils.create[ParentMsg]("dmt-enum") { case (msg, _) => gotEnum ! (msg == ParentMsg.Found); Some(msg) }
		refReply(resultCF(sys ? SystemMsg.registerAsChild(peer)))
		expectSuccessCF(sys ? Requeue(peer.id, ParentMsg.Found), Done)
		assert(waitFor(gotEnum, true))
		sys.close()
	}

	test("an Int system routes by its declared primitive tag") {
		val sys = Utils.newSystem[Int]("dmt-primitive")
		val actor = Utils.create[Int]("dmt-increment") { case (n, _) => Some(n + 1) }
		refReply(resultCF(sys ? SystemMsg.registerAsChild(actor)))
		expectSuccessCF(sys.ask(41, ActorPath.Local(actor.id)), 42)
		sys.close()
	}
}
