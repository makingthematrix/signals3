package io.github.makingthematrix.signals3.actors

import io.github.makingthematrix.signals3.BehId.*
import io.github.makingthematrix.signals3.FailId.*
import io.github.makingthematrix.signals3.PBehId.*
import io.github.makingthematrix.signals3.TBehId.*
import io.github.makingthematrix.signals3.actors.Actor.InvalidIdException
import io.github.makingthematrix.signals3.actors.ActorId.*
import io.github.makingthematrix.signals3.actors.HeartBeatId.*
import io.github.makingthematrix.signals3.*
import munit.FunSuite

import scala.concurrent.ExecutionContext
import scala.concurrent.duration.DurationLong
import scala.util.{Failure, Success, Try}

/**
 * Unit tests for [[Persistence]]: the singleton pattern (`set`, `apply`, `reset`,
 * default no-op backend), the [[ActorData]] / [[Persist]] / [[Serializer]] type definitions,
 * `Persistence.persist(actor)` (Phase 2), the on-close trigger (Phase 3),
 * and `Persistence.recover(actorId)` (Phase 4).
 *
 * Each test that depends on the singleton state sets it up explicitly at the start of its own
 * body — no `afterEach` reset, which could wipe another parallel suite's backend mid-flight
 * (see AGENTS.md Testing Notes).
 */
class PersistenceSpec extends FunSuite {

	// --- Test fixtures ---

	/** A minimal in-memory Persist backend for tests. */
	private class InMemoryPersist(fail: Boolean = false) extends Persist {
		private var stored: Map[ActorId, ActorData] = Map.empty
		override def persist(data: ActorData): Try[Unit] = if (!fail) {
			stored = stored + (data.id -> data)
			Success(())
		} else Failure(new IllegalStateException("Failure"))

		override def recover(actorId: ActorId): Try[ActorData] = stored.get(actorId) match {
			case Some(data) => Success(data)
			case None       => Failure(InvalidIdException(actorId))
		}
	}

	private def sampleActorData(id: ActorId = "test-actor".act): ActorData = ActorData(
		id = id,
		state = "counter:42",
		behaviorStack = List("pbeh-1".pbeh, "pbeh-2".pbeh),
		onInit = Set("beh-init".beh),
		onInitFailed = Set("fail-init".fail),
		onPause = Set.empty,
		onPauseFailed = Set("fail-pause".fail),
		onUnpause = Set.empty,
		onUnpauseFailed = Set.empty,
		onClose = Set("beh-close".beh),
		onCloseFailed = Set("fail-close".fail),
		onBeat = Set("tbeh-beat".tbeh),
		onBeatFailed = Set("fail-beat".fail),
		heartbeatId = "linear:100:5000".hb,
		children = Set("child-1".act),
		parent = "parent-1".act,
		system = "sys-1".act,
		tags = Set("log", "child"),
		messages = List("msg-1", "msg-2")
	)

	// --- Singleton pattern ---

	test("default backend is a no-op: persist succeeds, recover returns a failure") {
		Persistence.reset() // ensure default state regardless of test order
		val backend = Persistence()
		assertEquals(backend.persist(sampleActorData()), Success(()))
		assertEquals(backend.recover("any-id".act), Failure(InvalidIdException("any-id".act)))
	}

	test("set replaces the backend and apply returns it") {
		val mock = InMemoryPersist()
		Persistence.set(mock)
		assertEquals(Persistence(), mock)
		Persistence.reset()
	}

	test("reset restores the no-op default") {
		Persistence.set(InMemoryPersist())
		Persistence.reset()
		val backend = Persistence()
		assertEquals(backend.recover("any-id".act), Failure(InvalidIdException("any-id".act)))
		assertEquals(backend.persist(sampleActorData()), Success(()))
	}

	test("set backend actually stores and recovers data") {
		val mock = InMemoryPersist()
		Persistence.set(mock)
		val data = sampleActorData("actor-42".act)
		Persistence().persist(data)
		assertEquals(Persistence().recover("actor-42".act), Success(data))
		Persistence.reset()
	}

	// --- ActorData ---

	test("ActorData has version defaulting to 1") {
		assertEquals(sampleActorData().version, 1)
	}

	test("ActorData fields are accessible and correctly typed") {
		val data = sampleActorData()
		assertEquals(data.id, "test-actor".act)
		assertEquals(data.state, "counter:42")
		assertEquals(data.behaviorStack, List("pbeh-1".pbeh, "pbeh-2".pbeh))
		assertEquals(data.onInit, Set[BehId | TBehId]("beh-init".beh))
		assertEquals(data.onInitFailed, Set("fail-init".fail))
		assertEquals(data.onPause, Set.empty)
		assertEquals(data.onPauseFailed, Set("fail-pause".fail))
		assertEquals(data.onUnpause, Set.empty)
		assertEquals(data.onUnpauseFailed, Set.empty)
		assertEquals(data.onClose, Set[BehId | TBehId]("beh-close".beh))
		assertEquals(data.onCloseFailed, Set("fail-close".fail))
		assertEquals(data.onBeat, Set[BehId | TBehId]("tbeh-beat".tbeh))
		assertEquals(data.onBeatFailed, Set("fail-beat".fail))
		assertEquals(data.heartbeatId, "linear:100:5000".hb)
		assertEquals(data.children, Set("child-1".act))
		assertEquals(data.parent, "parent-1".act)
		assertEquals(data.system, "sys-1".act)
		assertEquals(data.tags, Set("log", "child"))
		assertEquals(data.messages, List("msg-1", "msg-2"))
	}

	// --- Serializer ---

	test("Serializer round-trip with a simple implementation") {
		val ser = summon[Serializer[Int]]
		assertEquals(ser.deserialize(ser.serialize(42)), Some(42))
		assertEquals(ser.serialize(42), "42")
	}

	// --- Phase 2: Persistence.persist(actor) ---

	test("persist(actor) captures state, behaviors, tags, and heartbeat") {
		val backend = InMemoryPersist()
		Persistence.set(backend)

		given ExecutionContext = ExecutionContext.global

		val behaviorId = Behaviors.registerPF[String, Int] { case (msg, actor) =>
			actor.state = actor.state + msg.length
			Some(msg)
		}

		val actor = ActorBuilder[String, Int](0)
			.withId(ActorId("persist-test-actor"))
			.withTags(Set(ActorTag.Log, ActorTag.Stats))
			.setBehavior(behaviorId)
			.build(initialize = false)

		val result = Persistence.persist(actor)
		assert(result.isSuccess, s"persist failed: $result")

		val recovered = backend.recover("persist-test-actor".act)
		assert(recovered.isSuccess)
		val data = recovered.get
		assertEquals(data.id, "persist-test-actor".act)
		assertEquals(data.state, "0")
		assertEquals(data.behaviorStack, List(behaviorId))
		assertEquals(data.tags, Set("log", "stats"))
		assertEquals(data.heartbeatId, Actor.defBeat.toId)
		assertEquals(data.parent, ActorId.Empty)
		assertEquals(data.system, ActorId.Empty)
		assertEquals(data.children, Set.empty)
		assertEquals(data.messages, List.empty)

		Persistence.reset()
	}

	test("persist(actor) captures pending messages without promises") {
		val backend = InMemoryPersist()
		Persistence.set(backend)

		given ExecutionContext = ExecutionContext.global

		val behaviorId = Behaviors.registerPF[String, Int] { case (msg, _) => Some(msg) }

		val actor = ActorBuilder[String, Int](0)
			.withId(ActorId("persist-msg-test"))
			.setBehavior(behaviorId)
			.build(initialize = false)

		// Send messages without initializing — they stay in the queue
		actor ! "hello"
		actor ! "world"

		// Give the stream a moment to deliver to the queue
		Thread.sleep(100)

		val result = Persistence.persist(actor)
		assert(result.isSuccess, s"persist failed: $result")

		val data = backend.recover("persist-msg-test".act).get
		assertEquals(data.messages.toSet, Set("hello", "world"))

		Persistence.reset()
	}

	test("persist(actor) returns Failure when serialization fails") {
		val backend = InMemoryPersist(fail = true)
		Persistence.set(backend)

		given ExecutionContext = ExecutionContext.global

		val actor = ActorBuilder[String, Int](0)
			.withId("persist-fail-test".act)
			.build(initialize = false)

		val result = Persistence.persist(actor)
		assert(result.isFailure, "expected Failure from throwing serializer")

		Persistence.reset()
	}

	test("persist(actor) captures all fields: lifecycle ids, system, parent, tags") {
		val backend = InMemoryPersist()
		Persistence.set(backend)

		given ExecutionContext = ExecutionContext.global

		// Register behaviors with unique ids for this test
		val behId = Behaviors.registerPF[String, Int] { case (msg, _) => Some(s"echo:$msg") }
		val initId = Behaviors.registerF(() => (), "spec-persist-init-")
		val pauseId = Behaviors.registerF(() => (), "spec-persist-pause-")
		val unpauseId = Behaviors.registerF(() => (), "spec-persist-unpause-")
		val closeId = Behaviors.registerF(() => (), "spec-persist-close-")
		val beatId = Behaviors.registerTF[String, Int](_ => (), "spec-persist-beat-")
		val initFailId = Behaviors.registerFailCase(_ => (), "spec-persist-init-fail-")
		val pauseFailId = Behaviors.registerFailCase(_ => (), "spec-persist-pause-fail-")
		val unpauseFailId = Behaviors.registerFailCase(_ => (), "spec-persist-unpause-fail-")
		val closeFailId = Behaviors.registerFailCase(_ => (), "spec-persist-close-fail-")
		val beatFailId = Behaviors.registerFailCase(_ => (), "spec-persist-beat-fail-")

		// Create a system and a parent actor
		val sys = ActorSystem[String]("persist-sys".act, Actor.defBeat)
		val parent = ActorBuilder[String, Int](0)
			.withId(ActorId("persist-parent"))
			.withSystem(sys)
			.build(initialize = false)

		// Build the test actor with all the trimmings.
		// initialize=false: onInit/onClose are one-shot registries — initializing
		// would fire and clear them before we snapshot. The ids added by
		// ActorBuilder via addId (not addOneShot) stay regardless.
		val actor = ActorBuilder[String, Int](42)
			.withId(ActorId("persist-full-test"))
			.withSystem(sys)
			.withParent(LocalActorRef(parent))
			.withTags(Set(ActorTag.Log, ActorTag.Stats, ActorTag.Child))
			.setBehavior(behId)
			.addOnInit(initId)
			.addOnInitFailed(initFailId)
			.addOnPause(pauseId)
			.addOnPauseFailed(pauseFailId)
			.addOnUnpause(unpauseId)
			.addOnUnpauseFailed(unpauseFailId)
			.addOnClose(closeId)
			.addOnCloseFailed(closeFailId)
			.addOnBeat(beatId)
			.addOnBeatFailed(beatFailId)
			.build(initialize = false)

		val result = Persistence.persist(actor)
		assert(result.isSuccess, s"persist failed: $result")

		val data = backend.recover("persist-full-test".act).get
		assertEquals(data.id, "persist-full-test".act)
		assertEquals(data.state, "42")
		assertEquals(data.behaviorStack, List(behId))
		// BaseActor adds its own internal onInit behavior (starts the beat) and
		// onInitFailed/onPauseFailed/onCloseFailed handlers, so those sets contain
		// both internal ids and ours. Use containment, not equality.
		assert(data.onInit.contains(initId), s"onInit should contain $initId, got ${data.onInit}")
		assert(data.onInitFailed.contains(initFailId), s"onInitFailed should contain $initFailId, got ${data.onInitFailed}")
		assertEquals(data.onPause, Set[BehId | TBehId](pauseId))
		assert(data.onPauseFailed.contains(pauseFailId), s"onPauseFailed should contain $pauseFailId, got ${data.onPauseFailed}")
		assertEquals(data.onUnpause, Set[BehId | TBehId](unpauseId))
		assertEquals(data.onUnpauseFailed, Set(unpauseFailId))
		assertEquals(data.onClose, Set[BehId | TBehId](closeId))
		assert(data.onCloseFailed.contains(closeFailId), s"onCloseFailed should contain $closeFailId, got ${data.onCloseFailed}")
		assertEquals(data.onBeat, Set[BehId | TBehId](beatId))
		assertEquals(data.onBeatFailed, Set(beatFailId))
		assertEquals(data.tags, Set("log", "stats", "child"))
		assertEquals(data.system, "persist-sys".act)
		assertEquals(data.parent, "persist-parent".act)
		assertEquals(data.heartbeatId, Actor.defBeat.toId)
		assertEquals(data.children, Set.empty)
		assertEquals(data.messages, List.empty)

		// Cleanup
		actor.close()
		parent.close()
		sys.close()
		Persistence.reset()
	}

	// --- Phase 3: On-close persistence trigger ---

	test("on-close trigger persists actor data when persistOnClose is true") {
		val backend = InMemoryPersist()
		Persistence.set(backend)

		given ExecutionContext = ExecutionContext.global

		val actor = ActorBuilder[String, Int](42)
			.withId(ActorId("persist-on-close-test"))
			.withPersistOnClose()
			.build(initialize = false)

		assert(actor.persistOnClose, "persistOnClose flag should be true")

		actor.close()

		val recovered = backend.recover("persist-on-close-test".act)
		assert(recovered.isSuccess, s"recover failed: $recovered")
		val data = recovered.getOrElse(fail("no data persisted on close"))
		assertEquals(data.id, "persist-on-close-test".act)
		assertEquals(data.state, "42")

		Persistence.reset()
	}

	test("on-close trigger does not persist when persistOnClose is false (default)") {
		val backend = InMemoryPersist()
		Persistence.set(backend)

		given ExecutionContext = ExecutionContext.global

		val actor = ActorBuilder[String, Int](42)
			.withId(ActorId("no-persist-on-close-test"))
			.build(initialize = false)

		assert(!actor.persistOnClose, "persistOnClose flag should be false by default")

		actor.close()

		val recovered = backend.recover("no-persist-on-close-test".act)
		assertEquals(recovered, Failure(InvalidIdException("no-persist-on-close-test".act)))

		Persistence.reset()
	}

	test("on-close persist failure does not prevent shutdown") {
		Persistence.set(InMemoryPersist(fail = true))

		given ExecutionContext = ExecutionContext.global

		val actor = ActorBuilder[String, Int](42)
			.withId(ActorId("persist-fail-on-close-test"))
			.withPersistOnClose()
			.build(initialize = false)

		actor.close()

		assert(actor.isClosed, "actor should be closed even when persist fails")

		Persistence.reset()
	}

	test("on-close trigger with no-op backend succeeds silently") {
		Persistence.reset() // ensure no-op backend

		given ExecutionContext = ExecutionContext.global

		val actor = ActorBuilder[String, Int](42)
			.withId(ActorId("persist-noop-backend-test"))
			.withPersistOnClose()
			.build(initialize = false)

		actor.close()
		assert(actor.isClosed, "actor should close cleanly with no-op backend")
	}

	test("on-close snapshot captures id-based lifecycle ids and pending messages (ordering)") {
		val backend = InMemoryPersist()
		Persistence.set(backend)

		given ExecutionContext = ExecutionContext.global

		// Id-based registration (addOnClose(behId) -> registry.addId) survives runOnClose;
		// one-shot registration (onClose { ... } -> registry.addOneShot) would be removed.
		val closeId = Behaviors.registerF(() => (), "spec-onclose-ordering-")
		val pauseId = Behaviors.registerF(() => (), "spec-onpause-ordering-")

		val actor = ActorBuilder[String, Int](42)
			.withId(ActorId("persist-ordering-test"))
			.withPersistOnClose()
			.addOnClose(closeId)
			.addOnPause(pauseId)
			.build(initialize = false)

		// Queue messages — they stay pending because the actor is not initialized
		actor ! "hello"
		actor ! "world"
		Thread.sleep(100) // allow the stream to deliver to the queue

		actor.close()

		val data = backend.recover("persist-ordering-test".act).getOrElse(fail("no data persisted on close"))

		// Id-based onClose behavior fired during runOnClose but stays in the registry
		// (only one-shots are removed), so it must appear in the snapshot.
		assert(data.onClose.contains(closeId),
			s"onClose should contain $closeId, got ${data.onClose}")
		assertEquals(data.onPause, Set[BehId | TBehId](pauseId))

		// Messages must be captured before failMsgEntries() drains the queue.
		assertEquals(data.messages.toSet, Set("hello", "world"))

		Persistence.reset()
	}

	// --- Phase 4: Recovery ---

	test("recover returns failure when no data exists") {
		Persistence.set(InMemoryPersist())

		given ExecutionContext = ExecutionContext.global

		val result = Persistence.recover[String, Int]("nonexistent".act)
		assertEquals(result, Failure(InvalidIdException("nonexistent".act)))

		Persistence.reset()
	}

	test("recover returns Failure when state deserialization fails") {
		val backend = InMemoryPersist()
		Persistence.set(backend)

		given ExecutionContext = ExecutionContext.global

		// Store data with a state that can't be deserialized as Int
		val data = sampleActorData("bad-state".act).copy(state = "not-a-number")
		backend.persist(data)

		val result = Persistence.recover[String, Int]("bad-state".act)
		assert(result.isFailure, s"expected Failure, got $result")
		assert(result.failed.get.isInstanceOf[Persistence.DeserializationException])

		Persistence.reset()
	}

	test("recover rebuilds actor with correct id, state, and tags") {
		val backend = InMemoryPersist()
		Persistence.set(backend)

		given ExecutionContext = ExecutionContext.global

		// Build and persist an actor
		val original = ActorBuilder[String, Int](42)
			.withId("recover-basic-test".act)
			.withTags(Set(ActorTag.Log, ActorTag.Stats))
			.build(initialize = false)
		Persistence.persist(original)

		// Recover it
		val result = Persistence.recover[String, Int]("recover-basic-test".act)
		assert(result.isSuccess, s"recover failed: $result")
		val recovered = result.getOrElse(fail("expected actor"))

		assertEquals(recovered.id, "recover-basic-test".act)
		assertEquals(recovered.state, 42)
		assertEquals(recovered.tags, Set[ActorTag](ActorTag.Log, ActorTag.Stats))

		recovered.close()
		original.close()
		Persistence.reset()
	}

	test("recover rebuilds behavior stack — recovered actor processes messages") {
		val backend = InMemoryPersist()
		Persistence.set(backend)

		given ExecutionContext = ExecutionContext.global

		val behaviorId = Behaviors.registerPF[String, Int] { case (msg, actor) =>
			actor.state = actor.state + msg.length
			Some(s"echo:$msg")
		}

		val original = ActorBuilder[String, Int](0)
			.withId("recover-behavior-test".act)
			.setBehavior(behaviorId)
			.build(initialize = false)
		Persistence.persist(original)

		val result = Persistence.recover[String, Int]("recover-behavior-test".act)
		assert(result.isSuccess, s"recover failed: $result")
		val recovered = result.getOrElse(fail("expected actor"))

		// The recovered actor should process messages with the restored behavior
		recovered ! "hello"
		Thread.sleep(300) // wait for beat to process
		assertEquals(recovered.state, 5) // "hello".length == 5

		recovered.close()
		original.close()
		Persistence.reset()
	}

	test("recover skips unregistered behavior ids with a warning") {
		val backend = InMemoryPersist()
		Persistence.set(backend)

		given ExecutionContext = ExecutionContext.global

		val behaviorId = Behaviors.registerPF[String, Int] { case (msg, _) => Some(msg) }

		val original = ActorBuilder[String, Int](0)
			.withId("recover-skip-behavior-test".act)
			.setBehavior(behaviorId)
			.build(initialize = false)
		Persistence.persist(original)

		// Unregister the behavior after persisting
		Behaviors.unregister(behaviorId)

		val result = Persistence.recover[String, Int]("recover-skip-behavior-test".act)
		assert(result.isSuccess, s"recover should succeed even with missing behavior: $result")
		val recovered = result.getOrElse(fail("expected actor"))

		// The actor should exist but have no behavior — it won't process messages
		assertEquals(recovered.state, 0)

		recovered.close()
		original.close()
		Persistence.reset()
	}

	test("recover restores pending messages") {
		val backend = InMemoryPersist()
		Persistence.set(backend)

		given ExecutionContext = ExecutionContext.global

		val behaviorId = Behaviors.registerPF[String, Int] { case (msg, actor) =>
			actor.state = actor.state + 1
			Some(msg)
		}

		val original = ActorBuilder[String, Int](0)
			.withId("recover-messages-test".act)
			.setBehavior(behaviorId)
			.build(initialize = false)

		// Queue messages before persisting
		original ! "msg1"
		original ! "msg2"
		Thread.sleep(100)

		Persistence.persist(original)

		val result = Persistence.recover[String, Int]("recover-messages-test".act)
		assert(result.isSuccess, s"recover failed: $result")
		val recovered = result.getOrElse(fail("expected actor"))

		// The recovered actor is initialized and should process the recovered messages
		Thread.sleep(300) // wait for beat to process
		assertEquals(recovered.state, 2) // two messages processed

		recovered.close()
		original.close()
		Persistence.reset()
	}

	test("recover skips unknown tags with a warning") {
		val backend = InMemoryPersist()
		Persistence.set(backend)

		given ExecutionContext = ExecutionContext.global

		// Store data with a mix of known and unknown tags
		val data = sampleActorData("recover-tags-test".act).copy(
			state = "42",
			tags = Set("log", "stats", "unknown-tag", "another-unknown")
		)
		backend.persist(data)

		val result = Persistence.recover[String, Int]("recover-tags-test".act)
		assert(result.isSuccess, s"recover failed: $result")
		val recovered = result.getOrElse(fail("expected actor"))

		// Only well-known tags should be restored
		assertEquals(recovered.tags, Set[ActorTag](ActorTag.Log, ActorTag.Stats))

		recovered.close()
		Persistence.reset()
	}

	test("round-trip: persist → recover → recovered actor behaves identically") {
		val backend = InMemoryPersist()
		Persistence.set(backend)

		given ExecutionContext = ExecutionContext.global

		val behaviorId = Behaviors.registerPF[String, Int] { case (msg, actor) =>
			msg match {
				case "increment" =>
					actor.state = actor.state + 1
					Some(s"count:${actor.state}")
				case "get" =>
					Some(s"count:${actor.state}")
				case _ => None
			}
		}

		val original = ActorBuilder[String, Int](10)
			.withId("recover-roundtrip-test".act)
			.withTags(Set(ActorTag.Log))
			.setBehavior(behaviorId)
			.build(initialize = false)

		Persistence.persist(original)

		val result = Persistence.recover[String, Int]("recover-roundtrip-test".act)
		assert(result.isSuccess, s"recover failed: $result")
		val recovered = result.getOrElse(fail("expected actor"))

		// Verify state
		assertEquals(recovered.state, 10)
		assertEquals(recovered.tags, Set[ActorTag](ActorTag.Log))

		// Verify behavior — send a message and check state change
		recovered ! "increment"
		Thread.sleep(300)
		assertEquals(recovered.state, 11)

		recovered.close()
		original.close()
		Persistence.reset()
	}

	test("recover returns Failure when backend returns Failure") {
		Persistence.set(InMemoryPersist(fail = true))

		given ExecutionContext = ExecutionContext.global

		// InMemoryPersist(fail=true) fails on persist, but recover still works.
		// Let me test with a backend that fails on recover.
		val failingBackend = new Persist {
			override def persist(data: ActorData): Try[Unit] = Success(())
			override def recover(actorId: ActorId): Try[ActorData] = Failure(new IllegalStateException("backend recover failure"))
		}
		Persistence.set(failingBackend)

		val result = Persistence.recover[String, Int]("any-id".act)
		assert(result.isFailure, s"expected Failure, got $result")

		Persistence.reset()
	}

	test("recover rebuilds multi-entry behavior stack in correct order") {
		val backend = InMemoryPersist()
		Persistence.set(backend)

		given ExecutionContext = ExecutionContext.global

		// Two behaviors: bottom behavior responds to "bottom", top to "top".
		// The stack is persisted top-first: [topId, bottomId].
		// Recovery must push bottomId first, then topId, so topId ends up on top.
		val bottomId = Behaviors.registerPF[String, Int] { case (msg, _) =>
			Some(s"bottom:$msg")
		}
		val topId = Behaviors.registerPF[String, Int] { case (msg, actor) =>
			actor.state = actor.state + 100
			Some(s"top:$msg")
		}

		// Push bottom first, then top — so top is the current behavior.
		val original = ActorBuilder[String, Int](0)
			.withId("recover-stack-order-test".act)
			.setBehavior(bottomId)
			.build(initialize = false)
		original.asInstanceOf[BaseActor[String, Int]].setBehavior(topId)

		Persistence.persist(original)

		// Verify the persisted stack is top-first: [topId, bottomId]
		val persisted = backend.recover("recover-stack-order-test".act).get
		assertEquals(persisted.behaviorStack, List(topId, bottomId))

		val result = Persistence.recover[String, Int]("recover-stack-order-test".act)
		assert(result.isSuccess, s"recover failed: $result")
		val recovered = result.getOrElse(fail("expected actor"))

		// The top behavior should be active — sending a message should trigger
		// the top behavior (state += 100), not the bottom one.
		recovered ! "test"
		Thread.sleep(300)
		assertEquals(recovered.state, 100, "top behavior should be active after recovery")

		// Unwind to verify the bottom behavior is still on the stack
		recovered.asInstanceOf[BaseActor[String, Int]].unwindBehavior()
		recovered ! "test2"
		Thread.sleep(300)
		// Bottom behavior doesn't modify state, so state stays at 100
		assertEquals(recovered.state, 100, "bottom behavior should not modify state")

		recovered.close()
		original.close()
		Persistence.reset()
	}

	test("recover restores heartbeat and lifecycle behaviors") {
		val backend = InMemoryPersist()
		Persistence.set(backend)

		given ExecutionContext = ExecutionContext.global

		var pauseCount = 0
		val pauseId = Behaviors.registerF(() => { pauseCount += 1 }, "spec-recover-pause-")
		val closeId = Behaviors.registerF(() => (), "spec-recover-close-")

		// Use a custom heartbeat interval to verify restoration
		val customBeat = HeartBeatStrategy.Linear(50L.millis)

		val original = ActorBuilder[String, Int](42)
			.withId("recover-heartbeat-lifecycle-test".act)
			.withHeartbeat(customBeat)
			.addOnPause(pauseId)
			.addOnClose(closeId)
			.build(initialize = false)

		Persistence.persist(original)

		val result = Persistence.recover[String, Int]("recover-heartbeat-lifecycle-test".act)
		assert(result.isSuccess, s"recover failed: $result")
		val recovered = result.getOrElse(fail("expected actor"))

		// Verify heartbeat was restored — check via toActorData
		val recoveredData = recovered.toActorData.get
		assertEquals(recoveredData.heartbeatId, customBeat.toId)

		// Verify lifecycle behavior was re-attached — pause should fire the behavior
		recovered.asInstanceOf[BaseActor[String, Int]].pause()
		assertEquals(pauseCount, 1, "onPause behavior should fire on recovered actor")

		recovered.close()
		original.close()
		Persistence.reset()
	}
}
