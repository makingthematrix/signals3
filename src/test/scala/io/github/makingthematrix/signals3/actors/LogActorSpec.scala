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

	// no Behaviors.reset() here: the "default-logger" behavior is registered once, at the initialization
	// of the LogActor object, and every test of this suite creates a LogActor. A reset between the tests
	// would wipe the registration, and the LogActor of the next test would be dormant (its id is fixed,
	// so a re-registration is impossible). All other ids of this suite are unique to their tests.
	override def beforeEach(context: BeforeEach): Unit = {
		eventContext.start()
	}

	override def afterEach(context: AfterEach): Unit = {
		eventContext.stop()
	}

	/** A [[CapturingLogger]] which also counts the reported messages in a signal, so a test
	  * can wait for a message which travels through the actors asynchronously.
	  */
	private class SignalingLogger extends CapturingLogger {
		val reported: SourceSignal[Int] = SourceSignal(0)
		val warned: SourceSignal[Int] = SourceSignal(0)
		val errored: SourceSignal[Int] = SourceSignal(0)

		override def info(source: String, msg: String, timestamp: Long): Unit = {
			super.info(source, msg, timestamp)
			reported.mutate(_ + 1)
		}

		override def warn(source: String, msg: String, timestamp: Long): Unit = {
			super.warn(source, msg, timestamp)
			warned.mutate(_ + 1)
		}

		override def error(source: String, msg: String, timestamp: Long): Unit = {
			super.error(source, msg, timestamp)
			errored.mutate(_ + 1)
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
		val actorId = "log-spec-sender".act
		val message = s"a custom log message of the $actorId"
		val sender = newActor(sys, actorId, { case (msg, actor) =>
			actor.logInfo(message)
			Some(s"$actorId: $msg")
		})
		expectSuccessCF(sender ? "go", s"$actorId: go")

		// 5. the custom logger intercepts the message, and it is the same one that was sent
		assert(waitFor(logger.reported, 1),
			s"the log message did not reach the custom logger within $Timeout; captured: ${logger.all}")
		assert(logger.all.contains(s"INFO $actorId: $message"),
			s"the custom logger received different messages than expected: ${logger.all}")

		Logger.reset()
		close(sender, logActor, sys)
	}

	test("an unregistered current behavior of an actor is reported with a warning routed to the LogActor") {
		val logger = SignalingLogger()
		Logger.set(logger)

		// 1. the actor system and its log actor
		val sys = newSystem[String]("log-spec-warn-system".act)
		val logActor = LogActor(sys)
		assert(Behaviors.isRegistered("default-logger".pbeh), "the default-logger behavior is not registered")

		// 2. a partial behavior is registered in Behaviors and set as the current behavior of a regular actor
		val deadId = "log-spec-dead-behavior".pbeh
		val dead: Behaviors.PF[String, Int] = { case (m, _) => Some(s"dead: $m") }
		assert(Behaviors.registerPBeh(deadId -> dead))
		val actorId = "log-spec-warn-actor".act
		val actor = ActorBuilder[String, Int](0)
			.withId(actorId)
			.setBehaviorPF { case (m, _) => Some(s"outer: $m") }
			.withSystem(sys)
			.build()
		expectSuccessCF(actor ? SetBehavior(deadId), Done)
		assertEquals(resultCF(actor ? "1"), "dead: 1")

		// 3. the behavior is unregistered; a new message received by the actor triggers the warning,
		//    the behavior stack is unwound and the previous behavior takes the message over
		assert(Behaviors.unregister(deadId))
		expectSuccessCF(actor ? "2", "outer: 2")

		// 4. the custom logger intercepts the warning, and it is about the dead behavior of the actor
		assert(waitFor(logger.warned, 1),
			s"the warning did not reach the custom logger within $Timeout; captured: ${logger.all}")
		assert(logger.all.contains(
			s"WARN $actorId: The partial behavior $deadId was unregistered but not removed from the registry stack of the actor ${actor.id}."),
			s"the custom logger received different messages than expected: ${logger.all}")

		Logger.reset()
		close(actor, logActor, sys)
	}

	test("a fire-and-forget failure reported by respondInvalidId reaches the Logger through the LogActor") {
		val logger = SignalingLogger()
		Logger.set(logger)

		// 1. the actor system and its log actor
		val systemId = "log-spec-invalid-id-system".act
		val sys = newSystem[String](systemId)
		val logActor = LogActor(sys)
		assert(Behaviors.isRegistered("default-logger".pbeh), "the default-logger behavior is not registered")

		// 2. a bang (no reply expected) asking for an actor which does not exist: the system can only
		//    answer InvalidId, and with no promise to respond to, respondInvalidId reports the id
		//    through the log path - here through the direct route of the system itself
		val missingId = "log-spec-nonexistent".act
		sys ! AskForRef(missingId)

		// 3. the custom logger intercepts the report, and it is about the invalid id
		assert(waitFor(logger.errored, 1),
			s"the report of the invalid id did not reach the custom logger within $Timeout; captured: ${logger.all}")
		assert(logger.all.contains(s"ERROR $systemId: Invalid ID: $missingId."),
			s"the custom logger received different messages than expected: ${logger.all}")

		Logger.reset()
		close(logActor, sys)
	}

	test("a log message in a system without a log actor is silently ignored") {
		val logger = SignalingLogger()
		Logger.set(logger)

		// 1. an actor system without a log actor: not having one is a deliberate decision of the user
		val sys = newSystem[String]("log-spec-no-log-actor-system".act)

		// 2. a regular actor of the system sends a log message; there is no log actor to route it to
		val message = "a log message which should be silently ignored"
		val sender = newActor(sys, "log-spec-silent-sender".act, { case (msg, actor) =>
			actor.logInfo(message)
			Some(s"log-spec-silent-sender: $msg")
		})
		expectSuccessCF(sender ? "go", "log-spec-silent-sender: go")

		// the reply proves the behavior ran, so the log message is in the system's stream already;
		// an ask to the system enqueued after it proves the system processed it
		resultCF(sys ? AskForRef(sender.id)) match {
			case r: Ref[?] => assertEquals(r.ref.id, sender.id)
			case other    => fail(s"Expected the ref of the sender, got $other")
		}

		// 3. the message was silently ignored: no complaint about the missing receiver, no delivery
		assert(!logger.all.exists(_.contains(message)),
			s"the log message of a system without a log actor was delivered: ${logger.all}")
		assert(!logger.all.exists(_.contains("Unable to find a receiver")),
			s"the system complained about a log message with no receiver: ${logger.all}")

		Logger.reset()
		close(sender, sys)
	}

	/** Sends debug probes to the log actor until one of them is delivered. The dispatch of a stream
	  * event is a separate, unordered future per event, so a `SetDebugLogging(true)` told before other
	  * messages cannot be assumed to be processed before them. The first delivered probe proves the
	  * flag was processed, and every message sent after the call returns is delivered.
	  *
	  * @param probe the text of the probe messages, unique to the calling test
	  */
	private def awaitDebugFlag(logActor: LogActor, logger: SignalingLogger, probe: String): Unit = {
		val start = System.currentTimeMillis()
		while (!logger.all.exists(m => m.contains("DEBUG") && m.contains(probe)) && System.currentTimeMillis() - start < 5000) {
			logActor ! LogMsg.Debug("".act, probe)
			Thread.sleep(100)
		}
		assert(logger.all.exists(m => m.contains("DEBUG") && m.contains(probe)),
			s"the debug flag was not processed within 5 seconds - no probe was delivered; captured: ${logger.all}")
	}

	test("with debug logging enabled, the log actor delivers the system's debug trace to the Logger") {
		val logger = SignalingLogger()
		Logger.set(logger)

		// 1. the actor system and its log actor
		val sys = newSystem[String]("log-spec-debug-system".act)
		val logActor = LogActor(sys)
		assert(Behaviors.isRegistered("default-logger".pbeh), "the default-logger behavior is not registered")

		// 2. the flag is turned on; the probe sync proves it was processed before the actor below
		//    is created, so its debug reports cannot be dropped
		logActor ! LogMsg.SetDebugLogging(true)
		awaitDebugFlag(logActor, logger, "the log-spec-debug probe")

		// 3. a new actor of the system: its registration report hops directly from the system, its
		//    initialization report arrives wrapped, one beat or two later - both reach the logger
		newActor(sys, "log-spec-debug-traced".act)

		val start = System.currentTimeMillis()
		while (System.currentTimeMillis() - start < 5000 &&
			!logger.all.exists(m => m.startsWith("DEBUG") && m.contains("log-spec-debug-traced") && m.contains("initialized"))) Thread.sleep(50)
		assert(logger.all.exists(m => m.startsWith("DEBUG") && m.contains("log-spec-debug-traced") && m.contains("initialized")),
			s"the initialization report did not reach the custom logger; captured: ${logger.all}")
		assert(logger.all.exists(m => m.startsWith("DEBUG") && m.contains("log-spec-debug-traced") && m.contains("registered")),
			s"the registration report did not reach the custom logger; captured: ${logger.all}")

		Logger.reset()
		close(logActor, sys)
	}

	test("a debug log message is dropped until the LogActor receives SetDebugLogging(true)") {
		val logger = SignalingLogger()
		Logger.set(logger)

		// 1. the actor system and its log actor; the debug flag of the log actor is off by default
		val sys = newSystem[String]("log-spec-debug-flag-system".act)
		val logActor = LogActor(sys)
		assert(Behaviors.isRegistered("default-logger".pbeh), "the default-logger behavior is not registered")

		// 2. a regular actor which logs a debug message and then an info message on every message
		//    it receives. The info message proves the route works - if it is delivered, the debug
		//    message right behind it reached the log actor too, so its drop is the flag's doing
		val sender = newActor(sys, "log-spec-debug-flag-sender".act, { case (msg, actor) =>
			actor.logDebug(s"a log-spec-debug-flag debug message sent with: $msg")
			actor.logInfo(s"log-spec-debug-flag-sync: $msg")
			Some(s"log-spec-debug-flag-sender: $msg")
		})

		// 3. while the flag is off, the debug message is dropped: with the flag off it cannot be
		//    delivered, whether it is already processed or still in flight
		expectSuccessCF(sender ? "go 1", "log-spec-debug-flag-sender: go 1")
		assert(waitFor(logger.reported, 1),
			s"the sync info message did not reach the custom logger within $Timeout; captured: ${logger.all}")
		assert(!logger.all.exists(m => m.startsWith("DEBUG") && m.contains("log-spec-debug-flag") && m.contains("go 1")),
			s"the log actor delivered a debug message while the flag was off: ${logger.all}")

		// 4. the flag is turned on - the probe sync proves it was processed
		logActor ! LogMsg.SetDebugLogging(true)
		awaitDebugFlag(logActor, logger, "the log-spec-debug-flag probe")

		// 5. the debug message sent now is delivered - exactly once, the messages before the flag
		//    cannot interfere
		expectSuccessCF(sender ? "go 2", "log-spec-debug-flag-sender: go 2")
		val start = System.currentTimeMillis()
		while (System.currentTimeMillis() - start < 5000 &&
			!logger.all.exists(m => m.startsWith("DEBUG") && m.contains("log-spec-debug-flag") && m.contains("go 2"))) Thread.sleep(50)
		assertEquals(logger.all.count(m => m.startsWith("DEBUG") && m.contains("log-spec-debug-flag") && m.contains("go 2")), 1,
			s"the debug message should have been delivered exactly once, after the flag: ${logger.all}")

		Logger.reset()
		close(sender, logActor, sys)
	}

	test("a trace log message is dropped until the LogActor receives SetDebugLogging(true)") {
		val logger = SignalingLogger()
		Logger.set(logger)

		// 1. the actor system and its log actor; the debug flag of the log actor is off by default,
		//    and it gates trace messages exactly like debug ones - trace is the more verbose level
		val sys = newSystem[String]("log-spec-trace-flag-system".act)
		val logActor = LogActor(sys)
		assert(Behaviors.isRegistered("default-logger".pbeh), "the default-logger behavior is not registered")

		// 2. a regular actor which logs a trace message and then an info message on every message
		//    it receives. The info message proves the route works - if it is delivered, the trace
		//    message right behind it reached the log actor too, so its drop is the flag's doing
		val sender = newActor(sys, "log-spec-trace-flag-sender".act, { case (msg, actor) =>
			actor.logTrace(s"a log-spec-trace-flag trace message sent with: $msg")
			actor.logInfo(s"log-spec-trace-flag-sync: $msg")
			Some(s"log-spec-trace-flag-sender: $msg")
		})

		// 3. while the flag is off, the trace message is dropped
		expectSuccessCF(sender ? "go 1", "log-spec-trace-flag-sender: go 1")
		assert(waitFor(logger.reported, 1),
			s"the sync info message did not reach the custom logger within $Timeout; captured: ${logger.all}")
		Thread.sleep(200) // let an in-flight trace message arrive, if it ever would
		assert(!logger.all.exists(m => m.startsWith("TRACE") && m.contains("log-spec-trace-flag") && m.contains("go 1")),
			s"the log actor delivered a trace message while the flag was off: ${logger.all}")

		// 4. the flag is turned on - the probe sync proves it was processed
		logActor ! LogMsg.SetDebugLogging(true)
		awaitDebugFlag(logActor, logger, "the log-spec-trace-flag probe")

		// 5. the trace message sent now is delivered - exactly once
		expectSuccessCF(sender ? "go 2", "log-spec-trace-flag-sender: go 2")
		val start = System.currentTimeMillis()
		while (System.currentTimeMillis() - start < 5000 &&
			!logger.all.exists(m => m.startsWith("TRACE") && m.contains("log-spec-trace-flag") && m.contains("go 2"))) Thread.sleep(50)
		assertEquals(logger.all.count(m => m.startsWith("TRACE") && m.contains("log-spec-trace-flag") && m.contains("go 2")), 1,
			s"the trace message should have been delivered exactly once, after the flag: ${logger.all}")

		Logger.reset()
		close(sender, logActor, sys)
	}
}
