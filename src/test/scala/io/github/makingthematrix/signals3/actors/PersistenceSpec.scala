package io.github.makingthematrix.signals3.actors

import munit.FunSuite
import scala.util.{Failure, Success, Try}
import scala.concurrent.ExecutionContext
import HeartBeatId.*
import ActorId.*
import io.github.makingthematrix.signals3.{Behaviors, BehId, FailId, PBehId, TBehId}
import io.github.makingthematrix.signals3.BehId.*
import io.github.makingthematrix.signals3.FailId.*
import io.github.makingthematrix.signals3.TBehId.*
import io.github.makingthematrix.signals3.PBehId.*

/**
 * Unit tests for [[Persistence]]: the singleton pattern (`set`, `apply`, `reset`,
 * default no-op backend), the [[ActorData]] / [[Persist]] / [[Serializer]] type definitions,
 * and `Persistence.persist(actor)` (Phase 2).
 *
 * `Persistence.recover(actorId)` is not tested here — it is `???` until Phase 4.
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

		override def recover(actorId: ActorId): Try[Option[ActorData]] = Success(stored.get(actorId))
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

	test("default backend is a no-op: persist succeeds, recover returns None") {
		Persistence.reset() // ensure default state regardless of test order
		val backend = Persistence()
		assertEquals(backend.persist(sampleActorData()), Success(()))
		assertEquals(backend.recover("any-id".act), Success(None))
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
		assertEquals(backend.recover("any-id".act), Success(None))
		assertEquals(backend.persist(sampleActorData()), Success(()))
	}

	test("set backend actually stores and recovers data") {
		val mock = InMemoryPersist()
		Persistence.set(mock)
		val data = sampleActorData("actor-42".act)
		Persistence().persist(data)
		assertEquals(Persistence().recover("actor-42".act), Success(Some(data)))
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
		val data = recovered.get.get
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

		val data = backend.recover("persist-msg-test".act).get.get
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

		val data = backend.recover("persist-full-test".act).get.get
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
		val data = recovered.get.getOrElse(fail("no data persisted on close"))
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
		assertEquals(recovered, Success(None))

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

		val data = backend.recover("persist-ordering-test".act).get.getOrElse(
			fail("no data persisted on close")
		)

		// Id-based onClose behavior fired during runOnClose but stays in the registry
		// (only one-shots are removed), so it must appear in the snapshot.
		assert(data.onClose.contains(closeId),
			s"onClose should contain $closeId, got ${data.onClose}")
		assertEquals(data.onPause, Set[BehId | TBehId](pauseId))

		// Messages must be captured before failMsgEntries() drains the queue.
		assertEquals(data.messages.toSet, Set("hello", "world"))

		Persistence.reset()
	}
}
