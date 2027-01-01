package io.github.makingthematrix.signals3.actors

import io.github.makingthematrix.signals3.BehId.*
import io.github.makingthematrix.signals3.Behaviors.*
import io.github.makingthematrix.signals3.PBehId.*
import io.github.makingthematrix.signals3.TBehId.*
import io.github.makingthematrix.signals3.Utils.*
import io.github.makingthematrix.signals3.actors.ActorId.*
import io.github.makingthematrix.signals3.actors.LogActor.LogMsg
import io.github.makingthematrix.signals3.actors.SystemMsg.*
import io.github.makingthematrix.signals3.{Behaviors, Closeable, CloseableFuture, EventContext, Logger, Signal, SourceSignal, SourceStream, Stream, Threading}
import munit.FunSuite

import scala.concurrent.TimeoutException
import scala.concurrent.duration.*
import scala.util.Try

class ActorSpec extends FunSuite{

	import Utils.*
	import Utils.MyMsg.*

	private val eventContext = EventContext()
	import Threading.defaultContext

	given Timeout: FiniteDuration = 1.seconds

	override def beforeEach(context: BeforeEach): Unit = {
		eventContext.start()
		Behaviors.reset()
	}

	override def afterEach(context: AfterEach): Unit = {
		eventContext.stop()
		Behaviors.reset()
	}

	test("Request-response message sending") {
		val actor = create[MyMsg]({ case (MyInt(msg), _) => Some(MyStr(s"Default: $msg")) })
		val response = actor ? MyInt(42)
		assertEquals(resultCF(response), MyStr("Default: 42"))
		close(actor)
	}

	test("Fire-and-forget message sending") {
		val received = Signal(false)
		val actor = create[Int, Boolean](false, { case (_, actor) =>
			actor.state = true
			received ! true
			None
		})
		actor ! 1
		waitFor(received, true)
		assert(actor.state)
		close(actor)
	}

	test("Concurrent message processing") {
		val actor = create[Int, Int](0, { case (msg, actor) =>
			actor.state += msg
			Some(actor.state)
		})

		waitFor(actor.isInitializedSignal, true)

		val futures: Seq[CloseableFuture[Int]] = (1 to 10).map {actor ? _}
		val results: CloseableFuture[Iterable[Int]] = CloseableFuture.sequence(futures)
		val finalResult: Int = resultCF(results)(using 2.seconds).max
		assertEquals(finalResult, 55)
		close(actor)
	}

	// ==================== Custom Heartbeat Strategies ====================

	test("Reactive heartbeat idles at longMs and reacts at shortMs") {
		val beats = Signal(0)
		val actor = ActorBuilder[Unit, Int](0)
			.setBehaviorPF { case _ => None }
			.withHeartbeat(HeartBeatStrategy.Reactive(20.millis, 200.millis))
			.addOnBeatTF { _ => beats.mutate(_ + 1) }
			.build()
		waitFor(actor.isInitializedSignal, true)
		Thread.sleep(200L) // warm-up: let any initial beat burst settle
		beats ! 0
		Thread.sleep(600L)
		// an idle Reactive actor beats at the long cadence (~200ms); a reverted inversion
		// would busy-beat at shortMs (~20ms) producing many more beats
		val count = beats.currentValue.getOrElse(0)
		assert(count >= 1, s"idle Reactive produced no beats in 600ms")
		assert(count <= 8, s"idle Reactive produced $count beats in 600ms; expected the long (200ms) cadence")
		close(actor)
	}

	test("CustomLinear heartbeat calls the interval function for each beat") {
		val calls = Signal(0)
		val beats = Signal(0)
		val actor = ActorBuilder[Unit, Int](0)
			.setBehaviorPF { case _ => None }
			.withHeartbeat(HeartBeatStrategy.CustomLinear { () => calls.mutate(_ + 1); 20.millis })
			.addOnBeatTF { _ => beats.mutate(_ + 1) }
			.build()
		waitFor(actor.isInitializedSignal, true)
		assert(waitFor(beats.map(_ >= 3), true))
		assert(waitFor(calls.map(_ >= 3), true))
		close(actor)
	}

	test("CustomLinear can change the interval dynamically at runtime") {
		val beats = Signal(0)
		@volatile var fast = true
		val actor = ActorBuilder[Unit, Int](0)
			.setBehaviorPF { case _ => None }
			.withHeartbeat(HeartBeatStrategy.CustomLinear { () => if fast then 20.millis
			else 300.millis
			})
			.addOnBeatTF { _ => beats.mutate(_ + 1) }
			.build()
		waitFor(actor.isInitializedSignal, true)
		assert(waitFor(beats.map(_ >= 3), true))
		fast = false
		val countWhenSlowed = beats.currentValue.getOrElse(0)
		Thread.sleep(400L)
		val countAfter = beats.currentValue.getOrElse(0)
		val slowWindowBeats = countAfter - countWhenSlowed
		// if the change was not picked up, the fast cadence would add ~20 beats in 400ms
		assert(slowWindowBeats <= 3, s"CustomLinear added $slowWindowBeats beats in 400ms after slowing down the interval")
		assert(slowWindowBeats >= 1, s"CustomLinear stopped beating after the interval change")
		close(actor)
	}

	test("a short heartbeat timeout fails a long-running behavior") {
		val slowBehavior: PF[Int, Unit] = {case (msg, _) => Thread.sleep(500L); Some(msg + 1)}
		val shortTimeout = ActorBuilder[Int]()
			.setBehaviorPF(slowBehavior)
			.withHeartbeat(HeartBeatStrategy.CustomLinear(() => 20.millis, 100.millis))
			.build()
		intercept[TimeoutException](resultCF(shortTimeout ? 1))
		close(shortTimeout)

		val longTimeout = ActorBuilder[Int]()
			.setBehaviorPF(slowBehavior)
			.withHeartbeat(HeartBeatStrategy.CustomLinear(() => 20.millis, 1500.millis))
			.build()
		val response = resultCF(longTimeout ? 1)(using 2.seconds)
		assertEquals(response, 2)
		close(longTimeout)
	}

	test("CustomReactive interval receives the current hasMsg state") {
		val flags = Signal(Seq.empty[Boolean])
		val actor = ActorBuilder[Int, Int](0)
			.setBehaviorPF { case (msg, _) => Some(msg + 1) }
			.withHeartbeat(HeartBeatStrategy.CustomReactive { hasMsg =>
				flags.mutate(_ :+ hasMsg)
				20.millis
			})
			.build()
		waitFor(actor.isInitializedSignal, true)
		assertEquals(resultCF(actor ? 1), 2)
		assert(waitFor(flags.map(_.contains(false)), true)) // idle beats report an empty queue
		assert(waitFor(flags.map(_.contains(true)), true)) // an incoming message reports a non-empty queue
		close(actor)
	}

	test("CustomReactive adapts its cadence to hasMsg") {
		val beats = Signal(0)
		val actor = ActorBuilder[Int, Int](0)
			.setBehaviorPF { case (msg, _) => Some(msg + 1) }
			.withHeartbeat(HeartBeatStrategy.CustomReactive { hasMsg => if hasMsg then 20.millis
			else 250.millis
			})
			.addOnBeatTF { _ => beats.mutate(_ + 1) }
			.build()
		waitFor(actor.isInitializedSignal, true)
		Thread.sleep(200L) // warm-up: let any initial beat burst settle
		beats ! 0
		Thread.sleep(600L)
		val idleBeats = beats.currentValue.getOrElse(0)
		assert(idleBeats <= 8, s"idle CustomReactive produced $idleBeats beats in 600ms; expected the slow (250ms) cadence")
		// a message must be answered on the fast cadence, well within the idle interval
		val fastResponse = resultCF(actor ? 1)(using 300.millis)
		assertEquals(fastResponse, 2)
		close(actor)
	}

	test("CustomReactive with zero interval forces an immediate beat") {
		val actor = ActorBuilder[Int, Int](0)
			.setBehaviorPF { case (msg, _) => Some(msg + 1) }
			.withHeartbeat(HeartBeatStrategy.CustomReactive { hasMsg => if hasMsg then 0.millis
			else 200.millis
			})
			.build()
		waitFor(actor.isInitializedSignal, true)
		Thread.sleep(150L) // settle on the slow idle cadence
		val start = System.nanoTime()
		val forcedResponse = resultCF(actor ? 1)(using 300.millis)
		assertEquals(forcedResponse, 2)
		val elapsedMs = (System.nanoTime() - start) / 1000000L
		// the zero interval forces a beat at once; waiting for the next scheduled 200ms beat would take much longer
		assert(elapsedMs < 150L, s"the message took $elapsedMs ms; expected an immediate forced beat")
		close(actor)
	}

	test("Spawn with a custom heartbeat strategy") {
		val beats = Signal(0)
		val parent = create[Unit, Int](0, { case _ => None })
		val child = spawn[Unit](parent) {
			SystemMsg.Spawn(actorId = "custom-beat-child".act,
				heartbeat = Some(HeartBeatStrategy.CustomLinear(() => 20.millis)),
				onBeat = Set(Behaviors.registerTF[Unit, Int] { _ => beats.mutate(_ + 1) }))
		}
		assert(waitFor(beats.map(_ >= 3), true))
		close(child)
		close(parent)
	}

	test("Actor.apply accepts a custom heartbeat strategy") {
		val pf: PF[Int, Unit] = {case (msg: Int, _) => Some(msg + 1)}
		val customBeat = HeartBeatStrategy.CustomLinear(() => 20.millis)
		val actor = Actor(pf, customBeat)
			.asInstanceOf[Actor[Int, Unit] & Closeable]
		assertEquals(resultCF(actor ? 1), 2)
		close(actor)
		// Actor.apply registers custom strategies in the HeartBeatStrategy registry
		// (vulnerability #2 fix) — unregister so the global registry stays clean for
		// the other suites running in parallel. A no-op if registration ever regresses.
		HeartBeatStrategy.unregister(HeartBeatStrategy.idOf(customBeat))
	}
	
	// ==================== Behavior Stack ====================

	test("SetBehavior pushes and UnwindBehavior pops the behavior stack") {
		val actor = create[String] { case (msg, _) => Some(s"Outer: $msg") }
		val inner: PF[String, Unit] = { case (msg, _) => Some(s"Inner: $msg") }
		Behaviors.registerPBeh("stack_inner".pbeh -> inner)

		assertEquals(resultCF(actor ? "1"), "Outer: 1")

		expectSuccessCF(actor ? SetBehavior("stack_inner".pbeh), Done)
		assertEquals(resultCF(actor ? "2"), "Inner: 2")

		expectSuccessCF(actor ? UnwindBehavior, Done)
		assertEquals(resultCF(actor ? "3"), "Outer: 3")

		close(actor)
	}

	test("SetBehavior with the id of the current behavior is a no-op") {
		val outer: PF[String, Unit] = { case (msg, _) => Some(s"Outer: $msg") }
		Behaviors.registerPBeh("noop_outer".pbeh -> outer)
		val actor = ActorBuilder[String]().setBehavior("noop_outer".pbeh).build()

		// setting the current behavior again succeeds without pushing it on the stack, so the single
		// unwind below pops the builder's behavior back to the empty-id sentinel - if the no-op pushed
		// the id instead, the behavior would be restored and the message would be handled
		expectSuccessCF(actor ? SetBehavior("noop_outer".pbeh), Done)
		expectSuccessCF(actor ? UnwindBehavior, Done)
		assert(tryResultCF(actor ? "1").isFailure, "setting the current behavior again should not push it on the stack")

		close(actor)
	}

	test("SetBehavior with an unknown id fails with InvalidId") {
		val actor = create[Int] { case _ => None }
		expectFailureCF(actor ? SetBehavior("no_such_behavior".pbeh), Actor.InvalidIdException("no_such_behavior".beh))
		close(actor)
	}

	test("UnwindBehavior below the last behavior is a silent no-op") {
		val outer: PF[String, Unit] = { case (msg, _) => Some(s"Outer: $msg") }
		Behaviors.registerPBeh("unwind_outer".pbeh -> outer)
		val actor = ActorBuilder[String]().setBehavior("unwind_outer".pbeh).build()

		// unwinding the only behavior empties the stack - the actor is dormant
		expectSuccessCF(actor ? UnwindBehavior, Done)
		assert(tryResultCF(actor ? "1").isFailure, "a message should not be handled with no current behavior")

		// unwinding the empty stack itself is a silent no-op
		expectSuccessCF(actor ? UnwindBehavior, Done)

		close(actor)
	}

	test("an actor without a behavior buffers messages until one is set") {
		val actor = ActorBuilder[String, Int](0).build()

		// the ask stays pending - a dormant actor buffers its messages, it has no behavior to fail with
		val cf = actor.ask("hello")
		Thread.sleep(200)
		assert(!cf.future.isCompleted, "the ask should stay pending while the actor has no behavior")

		// once a behavior is set, the buffered message is processed by it (system messages go first)
		Behaviors.registerPBeh("dormant-spec-pbeh".pbeh -> ({ case (m, _) => Some("got:" + m) }: PF[String, Int]))
		expectSuccessCF(actor ? SetBehavior("dormant-spec-pbeh".pbeh), Done)
		assertEquals(resultCF(cf), "got:hello")

		close(actor)
	}

	test("a message arriving after the current behavior was unregistered is handled by the previous behavior") {
		// the report of the dead behavior travels through the system's log path, so the actor needs
		// a system, and the system needs an actor registered with the Log tag - a small log sink
		// which counts the warnings it receives plays that role here
		val sys = newSystem[String]("dead-behavior-spec".act)
		val warnings = SourceSignal(0)
		val logSink = ActorBuilder[LogMsg, Int](0)
			.withId("dead-behavior-log-sink".act)
			.setBehaviorPF { case (_: LogMsg.Warn, _) => warnings.mutate(_ + 1); None }
			.withTags(Set(ActorTag.Log))
			.withSystem(sys)
			.build()
		val actor = ActorBuilder[String, Int](0)
			.setBehaviorPF { case (m, _) => Some(s"Outer:$m") }
			.withSystem(sys)
			.build()
		val inner: PF[String, Int] = { case (m, _) => Some(s"Inner:$m") }
		Behaviors.registerPBeh("dead-inner-spec".pbeh -> inner)
		expectSuccessCF(actor ? SetBehavior("dead-inner-spec".pbeh), Done)
		assertEquals(resultCF(actor ? "1"), "Inner:1")

		assert(Behaviors.unregister("dead-inner-spec".pbeh)) // the current behavior dies

		// the dead behavior is reported through the system's log path, unwound from the stack, and the previous one takes over
		assertEquals(resultCF(actor ? "2"), "Outer:2")
		assert(waitFor(warnings, 1)(using defaultContext, 5.seconds),
			"the dead current behavior should be reported exactly once")

		close(actor, logSink, sys)
	}

	test("a composite behavior drives the actor through its id") {
		val pfA: PF[String, Int] = { case ("a", _) => Some("A:a") }
		val pfB: PF[String, Int] = { case ("b", _) => Some("B:b") }
		PBeh.or("spec-actor-composite".pbeh, "ac-a".pbeh -> pfA, "ac-b".pbeh -> pfB)
		val actor = ActorBuilder[String, Int](0).setBehavior("spec-actor-composite".pbeh).build()

		assertEquals(resultCF(actor ? "a"), "A:a")
		assertEquals(resultCF(actor ? "b"), "B:b")
		close(actor)

		// an "and" composite stays partial: a message neither behavior handles ends with a failed ask, not a crash
		val pfC: PF[String, Int] = { case ("c", _) => Some("C:c") }
		PBeh.and("spec-actor-composite-and".pbeh, "ac-c".pbeh -> pfC, "ac-d".pbeh -> pfB)
		val actor2 = ActorBuilder[String, Int](0).setBehavior("spec-actor-composite-and".pbeh).build()
		assert(tryResultCF(actor2 ? "z").isFailure, "a message nobody handles should end up unhandled")
		close(actor2)
	}

	// ==================== Edge Cases ====================

	test("Actor closed while messages in-flight") {
		val actor = create[String] { case (msg, _) =>
			Thread.sleep(50)
			Some(s"Processed: $msg")
		}

		val futures = (1 to 5).map(n => actor ? n.toString)
		actor ! SystemMsg.Close
		waitFor(actor.isClosedSignal, true)

		val res = CloseableFuture.sequence(futures)
		tryResult(res.future)(using 2.seconds)
	}

	test("System messages with messages in queue") {
		val received = Signal(false)
		val actor = create[Int, Boolean](false, { case (_, actor) =>
			actor.state = true
			received ! true
			None
		})

		actor ! SystemMsg.Pause
		waitFor(actor.isPausedSignal, true)

		actor ! 1
		actor ! 2
		Thread.sleep(100)
		assert(!received.currentValue.contains(true))

		actor ! SystemMsg.Unpause
		waitFor(actor.isPausedSignal, false)
		waitFor(received, true)
		assert(actor.state)

		close(actor)
	}

	// ==================== Error Handling ====================

	test("Actor continues processing after behavior exception") {
		var callCount = 0
		val actor = create[String] { case (msg, _) =>
			callCount += 1
			if (msg == "1") throw new RuntimeException("Test error")
			else Some(s"Processed: $msg")
		}

		intercept[RuntimeException](resultCF(actor ? "1"))

		val response2 = actor ? "2"
		assertEquals(resultCF(response2), "Processed: 2")
		assertEquals(callCount, 2)
		close(actor)
	}

	// ==================== System Message with Response ====================

	test("Pause system message with response via ?") {
		val actor = create[Unit] { case _ => None }

		val pauseFuture = actor ? SystemMsg.Pause
		resultCF(pauseFuture)
		waitFor(actor.isPausedSignal, true)
		close(actor)
	}

	test("Unpause system message with response via ?") {
		val actor = create[Unit] { case _ => None }

		actor ! SystemMsg.Pause
		waitFor(actor.isPausedSignal, true)

		val unpauseFuture = actor ? SystemMsg.Unpause
		resultCF(unpauseFuture)
		waitFor(actor.isPausedSignal, false)
		close(actor)
	}

	// ==================== Close Response Guarantees ====================

	test("Close via ? completes only after actor is closed") {
		val actor = create[Unit] { case _ => None }

		val closeFuture = actor ? SystemMsg.Close

		// The future should NOT be completed yet
		val poll1 = Try(resultCF(closeFuture)(using 10.millis))
		assert(poll1.isFailure) // Should timeout because actor is not closed yet

		// Wait for the close to actually complete
		resultCF(closeFuture)(using 2.seconds)

		// Now the actor should be closed
		waitFor(actor.isClosedSignal, true)
	}

	test("Only the first close via ? completes, the next one fails") {
		val actor = create[Unit] { case _ => None }

		waitFor(actor.isInitializedSignal, true)

		val closeFuture1 = actor ? SystemMsg.Close
		resultCF(closeFuture1)

		val closeFuture2 = actor ? SystemMsg.Close
		val res = Try(resultCF(closeFuture2)(using 1.seconds))
		assert(res.isFailure) // should time out

		waitFor(actor.isClosedSignal, true)
	}

	test("Close via ? when actor has pending messages") {
		val received = Signal(false)
		val actor = create[Int] { case _ => received ! true; None }

		// Send a message that will take time
		actor ! 1

		// Close the actor - should wait for message to be processed
		val closeFuture = actor ? SystemMsg.Close

		awaitCF(closeFuture)(using 2.seconds)
		waitFor(actor.isClosedSignal, true)

		// The message should have been processed before close completed
		waitFor(received, true)
	}

	test("a failed close behavior keeps the actor open and the close can be retried") {
		val actor = create[Unit] { case _ => None }
		var firstAttempt = true
		var failed: Option[Throwable] = None
		actor.onClose { () => if (firstAttempt) {firstAttempt = false; throw new RuntimeException("close failed")} }
		actor.onCloseFailed { t => failed = Some(t) }

		// the close request fails with CloseFailedException
		intercept[Actor.CloseFailedException] {resultCF(actor ? SystemMsg.Close)}

		// nothing was closed: the actor stays open...
		assert(!actor.isClosed)
		// ...and the exception was reported to the close-failure behaviors
		assert(failed.exists(_.getMessage.contains("close failed")))

		// a retry, now without the throwing behavior, closes the actor normally
		assertEquals(resultCF(actor ? SystemMsg.Close), Done)
		waitFor(actor.isClosedSignal, true)
	}

	// ==================== in/out Stream Tests =====================

	test("in stream receives messages sent to actor") {
		val actor = create[Int] { case (msg, _) => Some(msg + 1) }
		val received = Signal(Seq.empty[Int])

		// Subscribe to in stream
		actor.in.foreach { msg => received.mutate(_ :+ msg) }

		// Send messages via in stream
		actor.in ! 1
		actor.in ! 2
		actor.in ! 3

		// Wait for messages
		waitForResult(received, Seq(1, 2, 3))

		close(actor)
	}

	test("out stream receives responses when behavior sends to it") {
		val actor = create[String] { case (msg, actor) =>
			// Behavior explicitly sends response to out stream
			actor.out ! s"Response: $msg"
			None
		}
		val responses = Signal(Seq.empty[String])

		// Subscribe to the out stream to receive responses
		actor.out.foreach { rsp =>
			responses.mutate(_ :+ rsp)
		}

		// Send messages via in stream
		actor.in ! "1"
		actor.in ! "2"

		// Wait for responses via out stream
		waitForResult(responses, Seq("Response: 1", "Response: 2"))

		close(actor)
	}

	test("in and out streams work together for bidirectional communication") {
		// This test demonstrates using in/out streams as an alternative to ! and ? operators
		val actor = create[String] { case (msg, actor) =>
			// The behavior processes the message and sends response to out stream
			actor.out ! s"Processed: $msg"
			None
		}

		val receivedResponses = Signal(Seq.empty[String])

		// Subscribe to out stream to receive responses
		actor.out.foreach { rsp =>
			receivedResponses.mutate(_ :+ rsp)
		}

		// Send messages via in stream
		actor.in ! "10"
		actor.in ! "20"
		actor.in ! "30"

		// Wait for all responses to be received via out stream
		waitForResult(receivedResponses, Seq("Processed: 10", "Processed: 20", "Processed: 30"))

		close(actor)
	}

	test("piping messages from external stream to actor in stream") {
		// This test demonstrates a real-world scenario where external events are piped to the actor
		val externalStream: SourceStream[String] = Stream()
		val actor = create[String] { case (msg, actor) =>
			// Behavior sends responses to out stream
			actor.out ! s"Handled: $msg"
			None
		}
		val received = Signal(Seq.empty[String])

		// Subscribe to actor's responses via out stream
		actor.out.foreach { rsp =>
			received.mutate(_ :+ rsp)
		}

		// Pipe external stream to actor's in stream
		externalStream.pipeTo(actor.in)

		// Send messages to external stream, which will be forwarded to actor
		externalStream ! "1"
		externalStream ! "2"
		externalStream ! "3"

		// Wait for responses via out stream
		waitForResult(received, Seq("Handled: 1", "Handled: 2", "Handled: 3"))

		close(actor)
	}

	// ==================== onInit Tests =====================

	test("onInit receives the actor as parameter") {
		var receivedActor: Option[Actor[String, Unit]] = None

		val actor = create[String]({ case (msg, _) => Some(s"Processed: $msg") }, onInit = { a => receivedActor = Some(a) })

		// onInit should have received the actor
		assert(receivedActor.isDefined)
		assert(receivedActor.contains(actor))
		close(actor)
	}

	test("onInit is called before the actor starts processing messages") {
		val order = Signal(Seq.empty[String])

		val actor = create[String]({ case (msg, _) =>
			order.mutate(_ :+ "behavior")
			Some(s"Processed: $msg")
		}, onInit = { _ => order.mutate(_ :+ "onInit") })

		// Send a message immediately
		actor ! "1"

		// onInit should have been called before the behavior processes the message
		waitForResult(order, Seq("onInit", "behavior"))
		close(actor)
	}

	test("onInit with serial dispatch queue") {
		val initCalled = Signal(false)

		val actor =
			ActorBuilder[String]()
				.setBehaviorPF { case (msg, _) => Some(s"Processed: $msg") }
				.addOnInitF { () => initCalled ! true }
				.withSerialDispatch()
				.build()
				.asInstanceOf[Actor[String, String] & Closeable]

		waitFor(initCalled, true)
		close(actor)
	}

	test("onInit can send messages via out stream") {
		val initMessage = Signal("")

		val actor = create[String]({ case (msg, _) => Some(s"Processed: $msg") }, onInit = { actorImpl => actorImpl.out ! "Initialized" })

		actor.out.foreach { msg => initMessage ! msg }

		waitFor(initMessage, "Initialized")
		close(actor)
	}

	test("onInit can modify actor state") {
		val actor = create[MyMsg, Int](0, { case (_, actor) => Some(MyStr(s"State: ${actor.state}")) }, onInit = {_.state = 100})

		// State should have been modified by onInit
		assertEquals(actor.state, 100)

		val response = actor ? MyInt(1)
		assertEquals(resultCF(response), MyStr("State: 100"))
		close(actor)
	}

	test("onInit can send messages to external stream") {
		val externalStreamReceived = Signal(Seq.empty[String])
		val externalStream: SourceStream[String] = Stream()

		val actor = create[String]({ case (msg, _) => Some(s"Processed: $msg") },
			onInit = { _ =>
				externalStream ! "Actor initialized"
				externalStream ! "Ready to process"
			})

		externalStream.foreach { msg => externalStreamReceived.mutate(_ :+ msg) }

		waitForResult(externalStreamReceived, Seq("Actor initialized", "Ready to process"))
		close(actor)
	}

	test("onInit bidirectional handshake between two actors") {
		val handshakeComplete = Signal(false)

		// Create first actor with a reference to where the second will send its handshake
		val actor1 = create[String]({ case (msg, _) => Some(s"A1: $msg") })

		// Create second actor with onInit that sends a message to actor1's in stream
		val actor2 = create[String]({ case (msg, _) => Some(s"A2: $msg") }, onInit = { _ => actor1.in ! "42" })

		actor1.in.foreach { msg => if (msg == "42") handshakeComplete ! true }

		waitFor(handshakeComplete, true)

		close(actor1)
		close(actor2)
	}

	test("onInit exception handling with resource cleanup") {
		// onInit is called during initialization, and if it throws an exception, it's caught, logged,
		// and the external result remains simply that the actor is not initialized, but closed.
		val actor = create[Unit]({ case _ => None }, onInit = { _ => throw new RuntimeException("Init error") })
		assert(!actor.isInitialized)
		assert(actor.isClosed)
	}

	// an actor whose onBeat increments a counter in its state and reports it to `beats`
	private class BeatingBaseActor(beats: SourceSignal[Int])
		extends BaseActor[Unit, Int]("beating".act, 0, heartbeat = HeartBeatStrategy.Linear(20L.millis)){
		onBeat { actor =>
			actor.state += 1
			beats ! actor.state
		}
	}

	test("onBeat is called on every beat") {
		val beats = Signal(0)
		val actor = BeatingBaseActor(beats)
		actor.initialize()
		assert(waitFor(beats.map(_ >= 5), true))
		close(actor)
	}

	test("onBeat is not called while the actor is paused") {
		val beats = Signal(0)
		val actor = BeatingBaseActor(beats)
		actor.initialize()
		assert(waitFor(beats.map(_ >= 2), true))
		actor.pause()
		waitFor(actor.isPausedSignal, true)
		Thread.sleep(50L) // let a beat already in progress finish
		val countWhenPaused = actor.state
		Thread.sleep(200L)
		assertEquals(actor.state, countWhenPaused)
		actor.unpause()
		assert(waitFor(beats.map(_ > countWhenPaused), true))
		close(actor)
	}

	test("onBeat works with a serial dispatch queue") {
		val beats = Signal(0)
		val actor = ActorBuilder[Unit, Int](0)
			.setBehaviorPF { case _ => None }
			.addOnBeatTF { _ => beats.mutate(_ + 1) }
			.withSerialDispatch()
			.build()
		waitFor(actor.isInitializedSignal, true)
		assert(waitFor(beats.map(_ >= 3), true))
		close(actor)
	}

	test("onBeat can send messages via out stream") {
		val actor = ActorBuilder[String]()
			.setBehaviorPF { case (msg, _) => Some(s"Processed: $msg") }
			.withLinearHeartbeat(20L)
			.addOnBeatTF { a => a.out ! "beat" }
			.build()
		val beats = Signal(Seq.empty[String])
		actor.out.foreach { msg => beats.mutate(_ :+ msg) }
		waitFor(actor.isInitializedSignal, true)
		assert(waitFor(beats.map(_.size >= 3), true))
		close(actor)
	}

	// ==================== SystemMsg.AddOnBeat ====================

	test("AddOnBeat via ? responds with Done") {
		val beats = Signal(0)
		val actor = create[Unit, Int](0, { case _ => None })
		val cf = actor ? AddOnBeat(Behaviors.registerTF[Unit, Int] { _ => beats.mutate(_ + 1) })
		assertEquals(resultCF(cf), Done)
		assert(waitFor(beats.map(_ >= 2), true))
		close(actor)
	}

	test("AddOnBeat via ! applies the callback") {
		val beats = Signal(0)
		val actor = create[Unit, Int](0, { case _ => None })
		actor ! AddOnBeat(Behaviors.registerTF[Unit, Int] { _ => beats.mutate(_ + 1) })
		assert(waitFor(beats.map(_ >= 2), true))
		close(actor)
	}

	test("ResetOnBeat replaces the previous callback") {
		val beats1 = Signal(0)
		val beats2 = Signal(0)
		val actor = ActorBuilder[Unit, Int](0)
			.setBehaviorPF { case _ => None }
			.withLinearHeartbeat(20L)
			.addOnBeatTF { _ => beats1.mutate(_ + 1) }
			.build()
		assert(waitFor(beats1.map(_ >= 2), true))
		expectSuccessCF(actor ? ResetOnBeat, Done)
		val cf = actor ? AddOnBeat(Behaviors.registerTF[Unit, Int] { _ => beats2.mutate(_ + 1) })
		expectSuccessCF(cf, Done)
		val count1 = beats1.currentValue.getOrElse(0)
		assert(waitFor(beats2.map(_ >= 2), true)) // at least two beats since the swap
		Thread.sleep(60L) // long enough that a still-attached old callback would have fired
		assertEquals(beats1.currentValue.getOrElse(0), count1)
		close(actor)
	}

	test("AddOnBeat sent while paused takes effect after unpause") {
		val beats1 = Signal(0)
		val beats2 = Signal(0)
		val actor = ActorBuilder[Unit, Int](0)
			.setBehaviorPF { case _ => None }
			.withLinearHeartbeat(20L)
			.addOnBeatTF { _ => beats1.mutate(_ + 1) }
			.build()
		assert(waitFor(beats1.map(_ >= 2), true))
		actor ! SystemMsg.Pause
		waitFor(actor.isPausedSignal, true)
		Thread.sleep(50L) // let a beat already in progress finish
		expectSuccessCF(actor ? ResetOnBeat, Done)
		val countWhenPaused = beats1.currentValue.getOrElse(0)
		// system messages are processed even while the actor is paused
		val cf = actor ? AddOnBeat(Behaviors.registerTF[Unit, Int] { _ => beats2.mutate(_ + 1) })
		assertEquals(resultCF(cf), Done)
		// neither the old nor the new callback runs while paused
		Thread.sleep(100L)
		assertEquals(beats1.currentValue.getOrElse(0), countWhenPaused)
		assertEquals(beats2.currentValue.getOrElse(0), 0)
		assertEquals(resultCF(actor ? SystemMsg.Unpause), Done)
		// after unpause only the new callback fires
		assert(waitFor(beats2.map(_ >= 2), true))
		assertEquals(beats1.currentValue.getOrElse(0), countWhenPaused)
		close(actor)
	}

	test("ResetOnBeat + Actor.DoNothing actually does nothing") {
		val beats = Signal(0)
		val actor = ActorBuilder[Unit, Int](0)
			.setBehaviorPF { case _ => None }
			.withLinearHeartbeat(20L)
			.addOnBeatTF { _ => beats.mutate(_ + 1) }
			.build()
		assert(waitFor(beats.map(_ >= 2), true))
		expectSuccessCF(actor ? ResetOnBeat, Done)
		val cf = actor ? AddOnBeat(Behaviors.registerTF[Unit, Int]((_: MutableActor[Unit, Int]) => ()))
		assertEquals(resultCF(cf), Done)
		val count = beats.currentValue.getOrElse(0)
		Thread.sleep(100L) // several beats - the callback must stay disabled
		assertEquals(beats.currentValue.getOrElse(0), count)
		close(actor)
	}

	// ==================== SystemMsg lifecycle events ====================

	test("AddOnPause and RemoveOnPause via system messages") {
		val actor = create[String] { case (msg, _) => Some(msg) }
		var count = 0
		val id = Behaviors.registerF(() => count += 1, "spec-onpause-add")

		expectSuccessCF(actor ? SystemMsg.AddOnPause(id), Done)
		expectSuccessCF(actor ? SystemMsg.Pause, Done)
		assertEquals(count, 1)

		actor ! SystemMsg.RemoveOnPause(id)
		expectSuccessCF(actor ? SystemMsg.Unpause, Done)
		expectSuccessCF(actor ? SystemMsg.Pause, Done)
		assertEquals(count, 1) // the behavior was removed - the second pause runs nothing
		close(actor)
	}

	test("AddOnUnpause and RemoveOnUnpause via system messages") {
		val actor = create[String] { case (msg, _) => Some(msg) }
		var count = 0
		val id = Behaviors.registerF(() => count += 1, "spec-onunpause-add")

		expectSuccessCF(actor ? SystemMsg.Pause, Done)
		expectSuccessCF(actor ? SystemMsg.AddOnUnpause(id), Done)
		expectSuccessCF(actor ? SystemMsg.RemoveOnUnpause(id), Done)
		expectSuccessCF(actor ? SystemMsg.Unpause, Done)
		assertEquals(count, 0) // the behavior was removed before the unpause ran

		expectSuccessCF(actor ? SystemMsg.AddOnUnpause(id), Done)
		expectSuccessCF(actor ? SystemMsg.Pause, Done)
		expectSuccessCF(actor ? SystemMsg.Unpause, Done)
		assertEquals(count, 1)
		close(actor)
	}

	test("AddOnInit and ResetOnInit via system messages work only before initialization") {
		val countSignal = SourceSignal(0)
		val id = Behaviors.registerF(() => countSignal.mutate(_ + 1), "spec-oninit-add")
		val actor = new BaseActor[Unit, Int]("spec-addoninit-actor".act, 0, heartbeat = HeartBeatStrategy.Linear(20L.millis))
		assert(!actor.isInitialized)
		actor ! SystemMsg.AddOnInit(id)
		waitForResult(countSignal, 0)
		actor.initialize()
		waitFor(actor.isInitializedSignal, true)
		assert(actor.isInitialized)

		waitForResult(countSignal, 1)

		// the init event fires only once: adding the behavior again after the init ran does nothing
		actor ! SystemMsg.AddOnInit(id)

		Thread.sleep(100L)

		waitForResult(countSignal, 1)

		// ResetOnInit severs the (long dead) ids without a complaint
		expectSuccessCF(actor ? SystemMsg.ResetOnInit, Done)
		close(actor)
	}

	test("AddOnClose and RemoveOnClose via system messages") {
		var closed = false
		val id = Behaviors.registerF(() => closed = true, "spec-onclose-add")

		val actor = create[String] { case (msg, _) => Some(msg) }
		expectSuccessCF(actor ? SystemMsg.AddOnClose(id), Done)
		awaitCF(actor ? SystemMsg.RemoveOnClose(id))
		resultCF(actor ? SystemMsg.Close)
		waitFor(actor.isClosedSignal, true)
		assert(!closed) // the close behavior was removed before the close ran

		val actor2 = create[String] { case (msg, _) => Some(msg) }
		expectSuccessCF(actor2 ? SystemMsg.AddOnClose(id), Done)
		expectSuccessCF(actor2 ? SystemMsg.Close, Done)
		assert(closed) // this time the close behavior was attached and ran
	}

	test("a close behavior whose id is no longer registered at close time is reported (MEDIUM 3)") {
		 class TestLogger extends Logger {
			private val sb = StringBuilder()
			override def trace(source: String, msg: String, timestamp: Long): Unit = sb.append(s"TRACE $source: $msg")
			override def debug(source: String, msg: String, timestamp: Long): Unit = sb.append(s"DEBUG $source: $msg")
			override def info(source: String, msg: String, timestamp: Long): Unit = sb.append(s"INFO $source: $msg")
			override def warn(source: String, msg: String, timestamp: Long): Unit = sb.append(s"WARN $source: $msg")
			override def error(source: String, msg: String, timestamp: Long): Unit = sb.append(s"ERROR $source: $msg")
			override def error(source: String, msg: String, throwable: Throwable, timestamp: Long): Unit = sb.append(s"ERROR $source: $msg: ${throwable.getMessage}")

			def result(): String = sb.result()
		}

		val logger = TestLogger()
		Logger.set(logger)
		// MEDIUM 3 from BehaviorsRegistry.md: a stale id in a lifecycle set is a silent no-op today -
		// the event runs as if the behavior never existed, and nothing the user can observe says otherwise.
		// This test demands a report of the skipped id, so it FAILS while the bug is present.
		var closed = false
		assert(Behaviors.registerBeh("spec-stale-close-m3".beh -> (() => closed = true)))
		val actor = create[String] { case (msg, _) => Some(msg) }
		expectSuccessCF(actor ? SystemMsg.AddOnClose("spec-stale-close-m3".beh), Done)
		assert(Behaviors.unregister("spec-stale-close-m3".beh)) // the id goes stale after it was attached

		actor.close()

		waitFor(actor.isClosedSignal, true)
		// the close itself must still succeed, and the stale behavior must not run -
		// the demanded remedy is a report, not a failed event
		assert(!closed)
		val reported = logger.result().contains("spec-stale-close-m3")
		assert(reported,
			"the close event silently skipped a behavior whose id is no longer registered in Behaviors - " +
			"this must be reported somewhere the user can see")
		Logger.reset()
	}

	// ==================== Spawn and onBeat ====================

	test("Spawn with onBeat creates a child that calls the callback") {
		val beats = Signal(0)
		val parent = create[Unit, Int](0, { case _ => None })
		val child = spawn[Unit](parent) {
			SystemMsg.Spawn(actorId = "beating-child".act,
				heartbeat = Some(HeartBeatStrategy.Linear(20L.millis)),
				onBeat = Set(Behaviors.registerTF[Unit, Int] { _ => beats.mutate(_ + 1) }))
		}
		assert(waitFor(beats.map(_ >= 3), true))
		close(child)
		close(parent)
	}

	test("Spawn without onBeat; the child can get one later via AddOnBeat") {
		val beats = Signal(0)
		val parent = create[Unit, Int](0, { case _ => None })
		val child = spawn[Unit](parent) {
			SystemMsg.Spawn(actorId = "boring-child".act)
		}
		val cf = child ? AddOnBeat(Behaviors.registerTF[Unit, Int] { _ => beats.mutate(_ + 1) })
		assertEquals(resultCF(cf), Done)
		assert(waitFor(beats.map(_ >= 2), true))
		close(child)
		close(parent)
	}

	test("a spawned child does not inherit the parent's onBeat") {
		val beatenIds = Signal(Set.empty[ActorId])
		val parent = ActorBuilder[Unit, Int](0)
			.setBehaviorPF { case _ => None }
			.withLinearHeartbeat(20L)
			.addOnBeatTF { a => beatenIds.mutate(_ + a.id) }
			.build()
		val child = spawn[Unit](parent) {
			SystemMsg.Spawn(actorId = "child-no-onbeat".act)
		}
		assert(waitFor(beatenIds.map(_.nonEmpty), true))
		Thread.sleep(300L) // at 20ms beats an inherited callback would have fired multiple times
		val ids = beatenIds.currentValue.getOrElse(Set.empty)
		assert(ids.contains(parent.id))
		assert(!ids.contains("child-no-onbeat".act))
		close(child)
		close(parent)
	}

	// ==================== *ById wiring ====================

	test("onInitById attaches an initialization behavior before the actor is initialized") {
		var initialized = false
		assert(registerBeh("spec-oninit-byid".beh -> (() => initialized = true)))

		// the by-id behaviors must be attached before the actor is initialized
		val actor = new BaseActor[Unit, Int]("spec-oninit-byid-actor".act, 0)
		assert(!actor.isInitialized)
		assert(actor.onInit("spec-oninit-byid".beh))
		// an unregistered id is reported and attaches nothing
		assert(!actor.onInit("spec-never-registered-oninit".beh))

		actor.initialize()
		assert(actor.isInitialized)
		assert(initialized)

		// a behavior attached after the initialization is registered but will never run
		var late = false
		assert(registerBeh("spec-oninit-byid-late".beh -> (() => late = true)))
		assert(actor.onInit("spec-oninit-byid-late".beh))
		assert(!late)

		close(actor)
	}

	test("onBeatId attaches a heartbeat behavior from the behavior library") {
		val actor = new BaseActor[Unit, Int]("spec-onbeat-byid-actor".act, 0, heartbeat = HeartBeatStrategy.Linear(20L.millis))
		assert(registerTBeh[Unit, Int]("spec-onbeat-byid".tbeh -> { a => a.state += 1 }))
		assert(!actor.isInitialized)
		assert(actor.onBeat("spec-onbeat-byid".tbeh))
		assert(!actor.onBeat("spec-never-registered-tbeh".tbeh))

		actor.initialize()
		Thread.sleep(120L) // at 20ms beats the attached behavior must fire several times
		assert(actor.state >= 2)

		close(actor)
	}
}
