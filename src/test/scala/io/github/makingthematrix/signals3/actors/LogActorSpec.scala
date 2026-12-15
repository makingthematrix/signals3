package io.github.makingthematrix.signals3.actors

import io.github.makingthematrix.signals3.*
import SystemMsg.*
import actors.Utils.*
import io.github.makingthematrix.signals3.PBehId.*
import io.github.makingthematrix.signals3.actors.LogActor.LogMsg
import munit.FunSuite
import scala.concurrent.duration.*
import ActorId.*

/**
 * Unit tests for [[LogActor]]: its registration in an [[ActorSystem]] with `ActorTag.Log`,
 * the routing of a log message sent by another actor of the same system through the system
 * to the log actor, and its delivery to the [[Logger]].
 */
class LogActorSpec extends FunSuite {

	import Utils.*

	private val eventContext = EventContext()
	import Threading.defaultContext

	given Timeout: FiniteDuration = 5.seconds

	override def beforeEach(context: BeforeEach): Unit = {
		eventContext.start()
		Behaviors.reset()
	}

	override def afterEach(context: AfterEach): Unit = {
		eventContext.stop()
	}

	/** A [[CapturingLogger]] which also counts the reported messages in a signal, so a test
	  * can wait for a message which travels through the actors asynchronously.
	  */
	private class SignalingLogger extends CapturingLogger {
		val reported: SourceSignal[Int] = SourceSignal(0)

		override def info(msg: String): Unit = {
			super.info(msg)
			reported.mutate(_ + 1)
		}
	}

	test("a log message sent by a regular actor of the system reaches the Logger through the LogActor") {
		val logger = SignalingLogger()
		Logger.set(logger)

		// 1. the actor system
		val sys = newSystem[String]("log-spec-system".act)
		val logTags: Set[ActorTag] = Set(ActorTag.Log)

		// 2. the log actor: on init it registers itself in the system with tags = Set(ActorTag.Log)
		val logActor = LogActor(sys)
		assertEquals(logActor.tags, logTags)
		// its behavior is registered in Behaviors at the initialization of the LogActor object
		assert(Behaviors.isRegistered("default-logger".pbeh), "the default-logger behavior is not registered")
		// the system finds the log actor by the Log tag, with the LogMsg protocol
		resultCF(sys ? AskForRef(tags = logTags)) match {
			case r: Ref[?] =>
				assertEquals(r.ref.id, logActor.id)
				assertEquals(r.msgTag.runtimeClass, classOf[LogMsg])
			case other => fail(s"Expected the ref of the log actor for tags Set(Log), got $other")
		}

		// 3. one more, regular actor in the same system; when it receives a message, its behavior
		// 4. sends a custom log message through the actor's log API
		val message = "a custom log message of the log-spec sender"
		val sender = newActor(sys, "log-spec-sender".act, { case (msg, actor) =>
			actor.logInfo(message)
			Some(s"log-spec-sender: $msg")
		})
		expectSuccessCF(sender ? "go", "log-spec-sender: go")

		// 5. the custom logger intercepts the message, and it is the same one that was sent
		assert(waitFor(logger.reported, 1),
			s"the log message did not reach the custom logger within $Timeout; captured: ${logger.all}")
		assert(logger.all.contains(s"INFO $message"),
			s"the custom logger received different messages than expected: ${logger.all}")

		Logger.reset()
		close(sender, logActor, sys)
	}
}
