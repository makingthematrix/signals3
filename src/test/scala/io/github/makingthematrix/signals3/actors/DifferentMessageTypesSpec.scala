package io.github.makingthematrix.signals3.actors

import io.github.makingthematrix.signals3.Threading.defaultContext
import io.github.makingthematrix.signals3.Utils.{expectFailureCF, expectSuccessCF, resultCF, waitFor}
import io.github.makingthematrix.signals3.Signal
import munit.FunSuite

import scala.concurrent.duration.*
import scala.reflect.classTag

class DifferentMessageTypesSpec extends FunSuite {
	import AnyActorRef.*
	import SystemMsg.{Ref, Spawn}

	private given FiniteDuration = 5.seconds

	private enum ParentMsg {
		case SendTo(id: String)
		case FindPeer(id: String)
		case Found, Missing
	}
	private sealed trait ChildMsg
	private case class Note(text: String) extends ChildMsg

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
}
