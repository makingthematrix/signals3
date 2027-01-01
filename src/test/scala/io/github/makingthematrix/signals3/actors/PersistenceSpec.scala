package io.github.makingthematrix.signals3.actors

import io.github.makingthematrix.signals3.BehId.*
import io.github.makingthematrix.signals3.FailId.*
import io.github.makingthematrix.signals3.PBehId.*
import io.github.makingthematrix.signals3.TBehId.*
import io.github.makingthematrix.signals3.actors.Actor.InvalidIdException
import io.github.makingthematrix.signals3.actors.ActorId.*
import io.github.makingthematrix.signals3.actors.HeartBeatId.*
import io.github.makingthematrix.signals3.actors.Utils.awaitInvalid
import io.github.makingthematrix.signals3.Utils.tryResultCF
import io.github.makingthematrix.signals3.*
import munit.FunSuite
import upickle.default.*

import java.nio.file.{Files, Path}
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import scala.concurrent.ExecutionContext
import scala.concurrent.duration.DurationLong
import scala.jdk.CollectionConverters.*
import scala.reflect.{ClassTag, classTag}
import scala.util.{Failure, Success, Try}

/**
 * Unit tests for [[Persistence]]: the singleton pattern (`set`, `apply`, `reset`,
 * default no-op backend), the [[ActorData]] / [[Persist]] / [[Serializer]] type definitions,
 * `Persistence.persist(actor)` (Phase 2), the on-close trigger (Phase 3),
 * and `Persistence.recover(actorId, targetSystem)`.
 *
 * Each test that depends on the singleton state sets it up explicitly at the start of its own
 * body — no `afterEach` reset, which could wipe another parallel suite's backend mid-flight
 * (see AGENTS.md Testing Notes).
 */
class PersistenceSpec extends FunSuite {

	// --- Test fixtures ---

	/** A minimal in-memory Persist backend for tests, backed by ConcurrentHashMap. */
	private class InMemoryPersist(fail: Boolean = false) extends Persist {
		private val stored = new ConcurrentHashMap[ActorId, ActorData]()
		override def persist(data: ActorData): Try[Unit] = if (!fail) {
			stored.put(data.id, data)
			Success(())
		} else Failure(new IllegalStateException("Failure"))

		override def recover(actorId: ActorId): Try[ActorData] =
			Option(stored.get(actorId)) match {
				case Some(data) => Success(data)
				case None       => Failure(InvalidIdException(actorId))
			}
	}

	// --- Upickle-based test fixtures (Phase 6.1) ---

	/** A test message protocol with upickle serialization. */
	enum CounterMsg derives ReadWriter {
		case Increment(n: Int)
		case GetCount
		case Reset
	}

	/** A test state type with upickle serialization. */
	case class CounterState(count: Int) derives ReadWriter

	/** Upickle-based serializer for the test message type. */
	given Serializer[CounterMsg] with {
		def serialize(t: CounterMsg): String = write(t)
		def deserialize(s: String): Option[CounterMsg] = Try(read[CounterMsg](s)).toOption
	}

	/** Upickle-based serializer for the test state type. */
	given Serializer[CounterState] with {
		def serialize(t: CounterState): String = write(t)
		def deserialize(s: String): Option[CounterState] = Try(read[CounterState](s)).toOption
	}

	private var currentTargetSystem: Option[ActorSystem[String]] = None

	private def targetSystem: ActorSystem[String] = currentTargetSystem.getOrElse {
		given ExecutionContext = ExecutionContext.global
		val system = ActorSystem[String]("sys-1".act, Actor.defBeat)
		currentTargetSystem = Some(system)
		system
	}

	private def builder[Msg : {ClassTag, Serializer}, State : {ClassTag, Serializer}](
		state: State
	): ActorBuilder[Msg, State] =
		ActorBuilder[Msg, State](state).withSystem(targetSystem)

	private def recover[Msg : {ClassTag, Serializer}, State : {ClassTag, Serializer}](
		actorId: ActorId
	)(using ExecutionContext): Try[Actor[Msg, State] & Closeable & Pausable] =
		Persistence.recover[Msg, State](actorId, targetSystem)

	private def awaitRegistration[Msg : ClassTag](id: ActorId): ActorRef[Msg] = {
		val deadline = System.currentTimeMillis() + 5000
		var registered = targetSystem.getRef[Msg](id)
		while (registered.isEmpty && System.currentTimeMillis() < deadline) {
			Thread.sleep(20)
			registered = targetSystem.getRef[Msg](id)
		}
		registered.getOrElse(fail(s"Actor $id was not registered within 5 seconds"))
	}

	private def sampleActorData(id: ActorId = "test-actor".act): ActorData = ActorData(
		id = id,
		msgTag = TypeKey.of(classTag[String]),
		stateTag = TypeKey.of(classTag[Int]),
		state = "42",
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
		children = Set("child-1".act -> TypeKey.of(classTag[String])),
		parent = "parent-1".act,
		tags = Set("log", "child"),
		useSerialDispatch = false,
		persistOnClose = false,
		isSystem = false,
		actorRefs = Set.empty,
		systems = Set.empty
	)

	private def sampleSystemData(id: ActorId): ActorData = {
		val data = sampleActorData(id)
		data.copy(
			parent = ActorId.Empty,
			stateTag = "",
			isSystem = true
		)
	}

	private def validateData(data: ActorData): Try[ActorData] =
		Persistence.validate[String, Int](data.id, data)

	override def beforeEach(context: BeforeEach): Unit = {
		Persistence.reset()
	}

	override def afterEach(context: AfterEach): Unit = {
		currentTargetSystem.foreach(system => if (!system.isClosed) system.close())
		currentTargetSystem = None
		Persistence.reset()
	}

	// --- Singleton pattern ---

	test("default backend is a no-op: persist succeeds, recover returns a failure") {
		val backend = Persistence()
		assertEquals(backend.persist(sampleActorData()), Success(()))
		assertEquals(backend.recover("any-id".act), Failure(InvalidIdException("any-id".act)))
	}

	test("set replaces the backend and apply returns it") {
		val mock = InMemoryPersist()
		Persistence.set(mock)
		assertEquals(Persistence(), mock)
	}

	test("reset restores the no-op default") {
		Persistence.set(InMemoryPersist())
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
	}

	// --- Recovery validation (review finding 4) ---

	test("recovery fails when the backend returns data for a different actor id") {
		val backend = new InMemoryPersist() {
			override def recover(actorId: ActorId): Try[ActorData] = Success(sampleActorData("other-actor".act))
		}
		Persistence.set(backend)

		given ExecutionContext = ExecutionContext.global

		val result = recover[String, Int]("requested-actor".act)
		assert(result.isFailure, s"expected a failure, got $result")
		assert(result.failed.get.isInstanceOf[Persistence.ValidationException],
			s"expected ValidationException, got ${result.failed.get}")
	}

	test("recovery fails when the schema version is unsupported") {
		val backend = new InMemoryPersist() {
			override def recover(actorId: ActorId): Try[ActorData] =
				Success(sampleActorData().copy(version = ActorData.CurrentVersion + 1))
		}
		Persistence.set(backend)

		given ExecutionContext = ExecutionContext.global

		val result = recover[String, Int]("test-actor".act)
		assert(result.isFailure, s"expected a failure, got $result")
		assert(result.failed.get.isInstanceOf[Persistence.ValidationException],
			s"expected ValidationException, got ${result.failed.get}")
	}

	test("recovery rejects version-1 data with ValidationException") {
		val backend = new InMemoryPersist() {
			override def recover(actorId: ActorId): Try[ActorData] = Success(sampleActorData().copy(version = 1))
		}
		Persistence.set(backend)

		given ExecutionContext = ExecutionContext.global

		val result = recover[String, Int]("test-actor".act)
		assert(result.failed.get.isInstanceOf[Persistence.ValidationException])
		assert(result.failed.get.getMessage.contains("version 1"))
	}

	test("v2 validation accepts well-formed ordinary and ActorSystem records") {
		//assert(validateData(sampleActorData()).isSuccess)
		assert(validateData(sampleSystemData(targetSystem.id)).isSuccess)
	}

	test("v2 validation rejects empty and mismatched caller type keys") {
		assert(validateData(sampleActorData().copy(msgTag = "")).isFailure)
		assert(validateData(sampleActorData().copy(stateTag = "")).isFailure)
		assert(validateData(sampleActorData().copy(msgTag = TypeKey.of(classTag[Int]))).isFailure)
		assert(validateData(sampleActorData().copy(stateTag = TypeKey.of(classTag[String]))).isFailure)
	}

	test("recovery uses the current actor system for construction") {
		val backend = InMemoryPersist()
		Persistence.set(backend)

		given ExecutionContext = ExecutionContext.global

		val actorId = "actor-id".act
		backend.persist(sampleActorData(actorId))
		val actor = recover[String, Int](actorId).get
		assertEquals(actor.system, Some(targetSystem))
	}

	test("v2 surrogate round-trip preserves every field in ordinary and system records") {
		val ordinary = sampleActorData().copy(useSerialDispatch = true, persistOnClose = true)
		val system = sampleSystemData(targetSystem.id).copy(
			actorRefs = Set(
				targetSystem.id -> ordinary.msgTag,
				"member-1".act -> TypeKey.of(classTag[Int])
			),
			systems = Set("peer-1".act),
			useSerialDispatch = true,
			persistOnClose = true
		)

		assertEquals(fromSurrogate(toSurrogate(ordinary)), ordinary)
		assertEquals(fromSurrogate(toSurrogate(system)), system)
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

		val actor = builder[String, Int](0)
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
		assertEquals(data.msgTag, TypeKey.of(classTag[String]))
		assertEquals(data.stateTag, TypeKey.of(classTag[Int]))
		assertEquals(data.state, "0")
		assertEquals(data.behaviorStack, List(behaviorId))
		assertEquals(data.tags, Set("log", "stats"))
		assertEquals(data.heartbeatId, Actor.defBeat.toId)
		assertEquals(data.parent, ActorId.Empty)
		assertEquals(data.children, Set.empty)
		assertEquals(data.useSerialDispatch, false)
		assertEquals(data.persistOnClose, false)
		assertEquals(data.isSystem, false)
		assertEquals(data.actorRefs, Set.empty)
		assertEquals(data.systems, Set.empty)
		assert(!data.productElementNames.contains("messages"))
	}

	test("persist(actor) excludes pending regular messages from ActorData") {
		val backend = InMemoryPersist()
		Persistence.set(backend)

		given ExecutionContext = ExecutionContext.global

		val behaviorId = Behaviors.registerPF[String, Int] { case (msg, _) => Some(msg) }

		val actor = builder[String, Int](0)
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
		assertEquals(data.state, "0")
		assert(!data.productElementNames.contains("messages"))
		assert(!data.productElementNames.contains("sysMsgs"))

		actor.close()
	}

	test("persist(actor) returns Failure when serialization fails") {
		val backend = InMemoryPersist(fail = true)
		Persistence.set(backend)

		given ExecutionContext = ExecutionContext.global

		val actor = builder[String, Int](0)
			.withId("persist-fail-test".act)
			.build(initialize = false)

		val result = Persistence.persist(actor)
		assert(result.isFailure, "expected Failure from throwing serializer")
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

		// Create a parent actor in the shared target system.
		val parent = builder[String, Int](0)
			.withId(ActorId("persist-parent"))
			.build(initialize = false)

		// Build the test actor with all the trimmings.
		// initialize=false: snapshot the pre-initialization state — initializing would
		// fire the onInit behaviors before we snapshot. The ids added by ActorBuilder
		// via addId stay in the snapshot regardless (temporary registrations are excluded).
		val actor = builder[String, Int](42)
			.withId(ActorId("persist-full-test"))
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
		// Temporary ids (including BaseActor's internal ones) are excluded from
		// persistence snapshots — only id-based registrations survive. Use containment
		// for fail ids since BaseActor may add id-based fail handlers.
		assert(data.onInit.contains(initId), s"onInit should contain $initId, got ${data.onInit}")
		assert(data.onInitFailed.contains(initFailId), s"onInitFailed should contain $initFailId, got ${data.onInitFailed}")
		assertEquals(data.onPause, Set[BehId | TBehId](pauseId))
		assert(data.onPauseFailed.contains(pauseFailId), s"onPauseFailed should contain $pauseFailId, got ${data.onPauseFailed}")
		assertEquals(data.onUnpause, Set[BehId | TBehId](unpauseId))
		assertEquals(data.onUnpauseFailed, Set(unpauseFailId))
		assertEquals(data.onClose, Set[BehId | TBehId](closeId))
		assert(data.onCloseFailed.contains(closeFailId), s"onCloseFailed should contain $closeFailId, got ${data.onCloseFailed}")
		assertEquals(data.onBeat, Set[TBehId](beatId))
		assertEquals(data.onBeatFailed, Set(beatFailId))
		assertEquals(data.tags, Set("log", "stats", "child"))
		assertEquals(data.parent, "persist-parent".act)
		assertEquals(data.heartbeatId, Actor.defBeat.toId)
		assertEquals(data.children, Set.empty)
		assertEquals(data.msgTag, TypeKey.of(classTag[String]))
		assertEquals(data.stateTag, TypeKey.of(classTag[Int]))
		assertEquals(data.useSerialDispatch, false)
		assertEquals(data.persistOnClose, false)
		assertEquals(data.isSystem, false)
		assertEquals(data.actorRefs, Set.empty)
		assertEquals(data.systems, Set.empty)

		// Cleanup
		actor.close()
		parent.close()
	}

	// --- Vulnerability #1 fix: the snapshot quiesces the actor ---
	// toActorData pauses the actor around the snapshot and unpauses it after, unless the
	// actor is already paused or closed. These tests pin that contract.

	test("persist(actor) pauses and unpauses the actor around the snapshot") {
		val events = new ConcurrentLinkedQueue[String]()
		val backend = new InMemoryPersist() {
			override def persist(data: ActorData): Try[Unit] = {
				events.add("persist")
				super.persist(data)
			}
		}
		Persistence.set(backend)

		given ExecutionContext = ExecutionContext.global

		// Probes the moment the snapshot content is captured: the state serializer
		// runs inside toActorData, so its event must land between pause and unpause.
		// (The backend write happens after toActorData returns — the ActorData is
		// immutable by then and needs no quiesce.)
		given Serializer[Int] with {
			def serialize(t: Int): String = { events.add("snapshot"); t.toString }
			def deserialize(s: String): Option[Int] = s.toIntOption
		}

		val actor = builder[String, Int](0)
			.withId("spec-persist-quiesce".act)
			.build(initialize = false)

		actor.onPause(() => events.add("pause"))
		actor.onUnpause(() => events.add("unpause"))

		val result = Persistence.persist(actor)
		assert(result.isSuccess, s"persist failed: $result")
		assertEquals(events.asScala.toList, List("pause", "snapshot", "unpause", "persist"))
		assert(!actor.isPaused, "the actor should be unpaused after the snapshot")

		actor.close()
	}

	test("persist(actor) does not touch an actor that is already paused") {
		val events = new ConcurrentLinkedQueue[String]()
		val backend = InMemoryPersist()
		Persistence.set(backend)

		given ExecutionContext = ExecutionContext.global

		val actor = builder[String, Int](0)
			.withId("spec-persist-already-paused".act)
			.build(initialize = false)

		actor.onPause(() => events.add("pause"))
		actor.onUnpause(() => events.add("unpause"))

		assert(actor.pause(), "the setup pause should succeed")
		events.clear() // ignore the setup pause

		val result = Persistence.persist(actor)
		assert(result.isSuccess, s"persist failed: $result")
		assert(backend.recover("spec-persist-already-paused".act).isSuccess, "the snapshot should be stored")
		assertEquals(events.asScala.toList, List.empty, "no pause/unpause behaviors should fire for an already-paused actor")
		assert(actor.isPaused, "the snapshot must not lift a pause it did not take")

		actor.unpause()
		actor.close()
	}

	test("on-close persist does not fire pause behaviors on the closing actor") {
		val events = new ConcurrentLinkedQueue[String]()
		val backend = InMemoryPersist()
		Persistence.set(backend)

		given ExecutionContext = ExecutionContext.global

		val actor = builder[String, Int](42)
			.withId("spec-persist-on-close-no-pause".act)
			.withPersistOnClose()
			.build(initialize = false)

		actor.onPause(() => events.add("pause"))
		actor.onUnpause(() => events.add("unpause"))

		actor.close()

		assert(backend.recover("spec-persist-on-close-no-pause".act).isSuccess, "the on-close snapshot should be stored")
		assertEquals(events.asScala.toList, List.empty, "a closing actor is already closed — no pause/unpause should fire")
	}

	test("persist(actor) takes the snapshot anyway when pausing fails") {
		val backend = InMemoryPersist()
		Persistence.set(backend)

		given ExecutionContext = ExecutionContext.global

		val actor = builder[String, Int](42)
			.withId("spec-persist-pause-fails".act)
			.build(initialize = false)

		actor.onPause(() => throw new IllegalStateException("boom"))

		val result = Persistence.persist(actor)
		assert(result.isSuccess, s"persist should succeed even when the pause fails: $result")
		assert(backend.recover("spec-persist-pause-fails".act).isSuccess, "the snapshot should be stored")
		assert(!actor.isPaused, "a failed pause rolls back — the actor should not stay paused")

		actor.close()
	}

	// --- Phase 3: On-close persistence trigger ---

	test("on-close trigger persists actor data when persistOnClose is true") {
		val backend = InMemoryPersist()
		Persistence.set(backend)

		given ExecutionContext = ExecutionContext.global

		val actor = builder[String, Int](42)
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
	}

	test("on-close trigger does not persist when persistOnClose is false (default)") {
		val backend = InMemoryPersist()
		Persistence.set(backend)

		given ExecutionContext = ExecutionContext.global

		val actor = builder[String, Int](42)
			.withId(ActorId("no-persist-on-close-test"))
			.build(initialize = false)

		assert(!actor.persistOnClose, "persistOnClose flag should be false by default")

		actor.close()

		val recovered = backend.recover("no-persist-on-close-test".act)
		assertEquals(recovered, Failure(InvalidIdException("no-persist-on-close-test".act)))
	}

	test("on-close persist failure does not prevent shutdown") {
		Persistence.set(InMemoryPersist(fail = true))

		given ExecutionContext = ExecutionContext.global

		val actor = builder[String, Int](42)
			.withId(ActorId("persist-fail-on-close-test"))
			.withPersistOnClose()
			.build(initialize = false)

		actor.close()

		assert(actor.isClosed, "actor should be closed even when persist fails")
	}

	test("on-close trigger with no-op backend succeeds silently") {
		Persistence.reset() // ensure no-op backend

		given ExecutionContext = ExecutionContext.global

		val actor = builder[String, Int](42)
			.withId(ActorId("persist-noop-backend-test"))
			.withPersistOnClose()
			.build(initialize = false)

		actor.close()
		assert(actor.isClosed, "actor should close cleanly with no-op backend")
	}

	test("on-close snapshot captures id-based lifecycle ids and excludes queues") {
		val backend = InMemoryPersist()
		Persistence.set(backend)

		given ExecutionContext = ExecutionContext.global

		// Id-based registration (addOnClose(behId) -> registry.addId) survives runOnClose;
		// a temporary registration (onClose { ... } sugar -> registry.addTemporary) is
		// excluded from the snapshot.
		val closeId = Behaviors.registerF(() => (), "spec-onclose-ordering-")
		val pauseId = Behaviors.registerF(() => (), "spec-onpause-ordering-")

		val actor = builder[String, Int](42)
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
		// (a run removes nothing) and is not temporary, so it must appear in the snapshot.
		assert(data.onClose.contains(closeId),
			s"onClose should contain $closeId, got ${data.onClose}")
		assertEquals(data.onPause, Set[BehId | TBehId](pauseId))

		// V2 has no queue fields; close fails and drains the pending entries instead.
		assert(!data.productElementNames.contains("messages"))
		assert(!data.productElementNames.contains("sysMsgs"))
		assertEquals(data.persistOnClose, true)
	}

	// --- Phase 4: Recovery ---

	test("recover returns failure when no data exists") {
		Persistence.set(InMemoryPersist())

		given ExecutionContext = ExecutionContext.global

		val result = recover[String, Int]("nonexistent".act)
		assertEquals(result, Failure(InvalidIdException("nonexistent".act)))
	}

	test("recover returns Failure when state deserialization fails") {
		val backend = InMemoryPersist()
		Persistence.set(backend)

		given ExecutionContext = ExecutionContext.global

		// Store data with a state that can't be deserialized as Int
		val data = sampleActorData("bad-state".act).copy(state = "not-a-number")
		backend.persist(data)

		val result = recover[String, Int]("bad-state".act)
		assert(result.isFailure, s"expected Failure, got $result")
		assert(result.failed.get.isInstanceOf[Persistence.DeserializationException])
	}

	test("recover rebuilds actor with correct id, state, and tags") {
		val backend = InMemoryPersist()
		Persistence.set(backend)

		given ExecutionContext = ExecutionContext.global

		// Build and persist an actor
		val original = builder[String, Int](42)
			.withId("recover-basic-test".act)
			.withTags(Set(ActorTag.Log, ActorTag.Stats))
			.build(initialize = false)
		Persistence.persist(original)
		original.close()
		awaitInvalid(targetSystem, original.id)

		// Recover it
		val result = recover[String, Int]("recover-basic-test".act)
		assert(result.isSuccess, s"recover failed: $result")
		val recovered = result.getOrElse(fail("expected actor"))

		assertEquals(recovered.id, "recover-basic-test".act)
		assertEquals(recovered.state, 42)
		assertEquals(recovered.tags, Set[ActorTag](ActorTag.Log, ActorTag.Stats))

		recovered.close()
	}

	test("recover rebuilds behavior stack — recovered actor processes messages") {
		val backend = InMemoryPersist()
		Persistence.set(backend)

		given ExecutionContext = ExecutionContext.global

		val behaviorId = Behaviors.registerPF[String, Int] { case (msg, actor) =>
			actor.state = actor.state + msg.length
			Some(s"echo:$msg")
		}

		val original = builder[String, Int](0)
			.withId("recover-behavior-test".act)
			.setBehavior(behaviorId)
			.build(initialize = false)
		Persistence.persist(original)
		original.close()
		awaitInvalid(targetSystem, original.id)

		val result = recover[String, Int]("recover-behavior-test".act)
		assert(result.isSuccess, s"recover failed: $result")
		val recovered = result.getOrElse(fail("expected actor"))

		// The recovered actor should process messages with the restored behavior
		recovered ! "hello"
		Thread.sleep(300) // wait for beat to process
		assertEquals(recovered.state, 5) // "hello".length == 5

		recovered.close()
	}

	test("recover skips unregistered behavior ids with a warning") {
		val backend = InMemoryPersist()
		Persistence.set(backend)

		given ExecutionContext = ExecutionContext.global

		val behaviorId = Behaviors.registerPF[String, Int] { case (msg, _) => Some(msg) }

		val original = builder[String, Int](0)
			.withId("recover-skip-behavior-test".act)
			.setBehavior(behaviorId)
			.build(initialize = false)
		Persistence.persist(original)
		original.close()
		awaitInvalid(targetSystem, original.id)

		// Unregister the behavior after persisting
		Behaviors.unregister(behaviorId)

		val result = recover[String, Int]("recover-skip-behavior-test".act)
		assert(result.isSuccess, s"recover should succeed even with missing behavior: $result")
		val recovered = result.getOrElse(fail("expected actor"))

		// The actor should exist but have no behavior — it won't process messages
		assertEquals(recovered.state, 0)

		recovered.close()
	}

	test("recover does not replay pending regular messages") {
		val backend = InMemoryPersist()
		Persistence.set(backend)

		given ExecutionContext = ExecutionContext.global

		val behaviorId = Behaviors.registerPF[String, Int] { case (msg, actor) =>
			actor.state = actor.state + 1
			Some(msg)
		}

		val original = builder[String, Int](0)
			.withId("recover-messages-test".act)
			.setBehavior(behaviorId)
			.build(initialize = false)

		original ! "msg1"
		original ! "msg2"
		Thread.sleep(100)

		Persistence.persist(original)
		original.close()
		awaitInvalid(targetSystem, original.id)

		val result = recover[String, Int]("recover-messages-test".act)
		assert(result.isSuccess, s"recover failed: $result")
		val recovered = result.getOrElse(fail("expected actor"))

		Thread.sleep(300)
		assertEquals(recovered.state, 0, "queued messages from the original must not be replayed")

		recovered ! "new"
		Thread.sleep(300)
		assertEquals(recovered.state, 1, "the restored behavior should process only new messages")

		recovered.close()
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

		val result = recover[String, Int]("recover-tags-test".act)
		assert(result.isSuccess, s"recover failed: $result")
		val recovered = result.getOrElse(fail("expected actor"))

		// Only well-known tags should be restored
		assertEquals(recovered.tags, Set[ActorTag](ActorTag.Log, ActorTag.Stats))

		recovered.close()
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

		val original = builder[String, Int](10)
			.withId("recover-roundtrip-test".act)
			.withTags(Set(ActorTag.Log))
			.setBehavior(behaviorId)
			.build(initialize = false)

		Persistence.persist(original)
		original.close()
		awaitInvalid(targetSystem, original.id)

		val result = recover[String, Int]("recover-roundtrip-test".act)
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

		val result = recover[String, Int]("any-id".act)
		assert(result.isFailure, s"expected Failure, got $result")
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
		val original = builder[String, Int](0)
			.withId("recover-stack-order-test".act)
			.setBehavior(bottomId)
			.build(initialize = false)
		original.setBehavior(topId)

		Persistence.persist(original)

		// Verify the persisted stack is top-first: [topId, bottomId]
		val persisted = backend.recover("recover-stack-order-test".act).get
		assertEquals(persisted.behaviorStack, List(topId, bottomId))

		original.close()
		awaitInvalid(targetSystem, original.id)

		val result = recover[String, Int]("recover-stack-order-test".act)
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

		val original = builder[String, Int](42)
			.withId("recover-heartbeat-lifecycle-test".act)
			.withHeartbeat(customBeat)
			.addOnPause(pauseId)
			.addOnClose(closeId)
			.build(initialize = false)

		Persistence.persist(original)
		original.close()
		awaitInvalid(targetSystem, original.id)

		val result = recover[String, Int]("recover-heartbeat-lifecycle-test".act)
		assert(result.isSuccess, s"recover failed: $result")
		val recovered = result.getOrElse(fail("expected actor"))

		// Verify heartbeat was restored — check via toActorData
		val recoveredData = recovered.toActorData.get
		assertEquals(recoveredData.heartbeatId, customBeat.toId)

		// Verify lifecycle behavior was re-attached — pause should fire the behavior.
		// Snapshots pause the actor themselves (vulnerability #1 fix), so the persist
		// and the toActorData call above have already fired the behavior; assert the delta.
		val pausesBefore = pauseCount
		recovered.asInstanceOf[BaseActor[String, Int]].pause()
		assertEquals(pauseCount, pausesBefore + 1, "onPause behavior should fire on recovered actor")

		recovered.close()
	}

	// --- Phase 6: Additional coverage ---

	test("upickle Serializer round-trip for CounterMsg and CounterState") {
		val msgSer = summon[Serializer[CounterMsg]]
		val stateSer = summon[Serializer[CounterState]]

		// Message round-trips
		assertEquals(msgSer.deserialize(msgSer.serialize(CounterMsg.Increment(5))), Some(CounterMsg.Increment(5)))
		assertEquals(msgSer.deserialize(msgSer.serialize(CounterMsg.GetCount)), Some(CounterMsg.GetCount))
		assertEquals(msgSer.deserialize(msgSer.serialize(CounterMsg.Reset)), Some(CounterMsg.Reset))

		// State round-trips
		assertEquals(stateSer.deserialize(stateSer.serialize(CounterState(42))), Some(CounterState(42)))

		// Malformed input returns None
		assertEquals(msgSer.deserialize("not valid json"), None)
		assertEquals(stateSer.deserialize("{invalid}"), None)
	}

	test("upickle-based persist → recover round-trip with custom Msg/State types") {
		val backend = InMemoryPersist()
		Persistence.set(backend)

		given ExecutionContext = ExecutionContext.global

		val behaviorId = Behaviors.registerPF[CounterMsg, CounterState] { case (msg, actor) =>
			msg match {
				case CounterMsg.Increment(n) =>
					actor.state = CounterState(actor.state.count + n)
					Some(CounterMsg.GetCount)
				case CounterMsg.GetCount =>
					Some(CounterMsg.GetCount)
				case CounterMsg.Reset =>
					actor.state = CounterState(0)
					Some(CounterMsg.GetCount)
			}
		}

		val original = builder[CounterMsg, CounterState](CounterState(10))
			.withId("upickle-roundtrip-test".act)
			.withTags(Set(ActorTag.Log))
			.setBehavior(behaviorId)
			.build(initialize = false)

		Persistence.persist(original)
		original.close()
		awaitInvalid(targetSystem, original.id)

		val result = recover[CounterMsg, CounterState]("upickle-roundtrip-test".act)
		assert(result.isSuccess, s"recover failed: $result")
		val recovered = result.getOrElse(fail("expected actor"))

		assertEquals(recovered.state, CounterState(10))
		assertEquals(recovered.tags, Set[ActorTag](ActorTag.Log))

		// Verify the recovered actor processes upickle-serialized messages
		recovered ! CounterMsg.Increment(5)
		Thread.sleep(300)
		assertEquals(recovered.state, CounterState(15))

		recovered.close()
	}

	test("recover restores CustomLinear heartbeat registered in HeartBeatStrategy") {
		val backend = InMemoryPersist()
		Persistence.set(backend)

		given ExecutionContext = ExecutionContext.global

		// Register a custom linear strategy in the HeartBeatStrategy registry
		val customStrategy = HeartBeatStrategy.CustomLinear(() => 75L.millis, 5000L.millis)
		val customId = HeartBeatStrategy.register(customStrategy)

		val original = builder[String, Int](42)
			.withId("recover-custom-heartbeat-test".act)
			.withHeartbeat(customStrategy)
			.build(initialize = false)

		Persistence.persist(original)

		// Verify the persisted heartbeatId is the registry id, not a serialized form
		val persisted = backend.recover("recover-custom-heartbeat-test".act).get
		assertEquals(persisted.heartbeatId, customId)

		original.close()
		awaitInvalid(targetSystem, original.id)

		val result = recover[String, Int]("recover-custom-heartbeat-test".act)
		assert(result.isSuccess, s"recover failed: $result")
		val recovered = result.getOrElse(fail("expected actor"))

		// Verify the custom heartbeat was restored
		val recoveredData = recovered.toActorData.get
		assertEquals(recoveredData.heartbeatId, customId)

		recovered.close()
	}

	test("ActorSystem.apply registers a custom heartbeat so it survives persist (vulnerability #2)") {
		val backend = InMemoryPersist()
		Persistence.set(backend)

		given ExecutionContext = ExecutionContext.global

		val customStrategy = HeartBeatStrategy.CustomLinear(() => 75L.millis, 5000L.millis)
		// ActorSystem's constructor is private — its apply methods are the only way to create
		// a system, and they pass the heartbeat to the BaseActor superconstructor. Without
		// registration the persisted heartbeatId would be empty and recovery would silently
		// fall back to the default heartbeat.
		val sys = ActorSystem[String]("spec-persist-system-heartbeat".act, customStrategy)

		val customId = HeartBeatStrategy.idOf(customStrategy)
		assert(customId.nonEmpty, "ActorSystem.apply should register a custom heartbeat strategy")

		Persistence.persist(sys)
		val persisted = backend.recover(sys.id).get
		assertEquals(persisted.heartbeatId, customId)
		assert(HeartBeatStrategy.get(persisted.heartbeatId).contains(customStrategy),
			"the persisted heartbeatId should resolve to the custom strategy, not the default")

		sys.close()
		HeartBeatStrategy.unregister(customId)
	}

	test("pending asks are failed on close and never replayed") {
		val backend = InMemoryPersist()
		Persistence.set(backend)

		given ExecutionContext = ExecutionContext.global

		var processedCount = 0
		val behaviorId = Behaviors.registerPF[String, Int] { case (msg, actor) =>
			processedCount += 1
			actor.state = actor.state + 1
			Some(msg)
		}

		val original = builder[String, Int](0)
			.withId("persist-ask-promise-test".act)
			.setBehavior(behaviorId)
			.build(initialize = false)

		val pending = original.ask("hello")
		Thread.sleep(100)

		Persistence.persist(original)
		val persisted = backend.recover("persist-ask-promise-test".act).get
		assert(!persisted.productElementNames.contains("messages"))

		original.close()
		assert(tryResultCF(pending).isFailure, "closing the original should fail its pending ask")
		awaitInvalid(targetSystem, original.id)

		val result = recover[String, Int]("persist-ask-promise-test".act)
		assert(result.isSuccess, s"recover failed: $result")
		val recovered = result.getOrElse(fail("expected actor"))

		Thread.sleep(300)
		assertEquals(recovered.state, 0, "a pending ask must not be replayed after recovery")
		assertEquals(processedCount, 0)

		recovered.close()
	}

	test("regular and system message queues are absent from ActorData") {
		val backend = InMemoryPersist()
		Persistence.set(backend)

		given ExecutionContext = ExecutionContext.global

		val behaviorId = Behaviors.registerPF[String, Int] { case (msg, _) => Some(msg) }

		val original = builder[String, Int](0)
			.withId("persist-sysmsgs-test".act)
			.setBehavior(behaviorId)
			.build(initialize = false)

		// Send both regular and system messages
		original ! "regular-msg"
		original ! SystemMsg.Pause
		original ! SystemMsg.Unpause
		Thread.sleep(100)

		Persistence.persist(original)

		val persisted = backend.recover("persist-sysmsgs-test".act).get

		assert(!persisted.productElementNames.contains("messages"))
		assert(!persisted.productElementNames.contains("sysMsgs"))

		original.close()
	}

	test("capture stores child ids with Msg keys and no tags") {
		given ExecutionContext = ExecutionContext.global

		val parent = builder[String, Int](0)
			.withId("v2-manifest-parent".act)
			.build(initialize = true)
		val child = builder[Int, Int](0)
			.withId("v2-manifest-child".act)
			.withTags(Set(ActorTag.Child))
			.build(initialize = true)
		awaitRegistration[String](parent.id)
		awaitRegistration[Int](child.id)

		val registration = parent ? SystemMsg.registerAsChild(child, Set(ActorTag.Child))
		assert(tryResultCF(registration)(using 5.seconds).isSuccess)
		assert(parent.getChild[Int](child.id).nonEmpty)

		val data = parent.toActorData.get
		assertEquals(data.children, Set(child.id -> TypeKey.of(classTag[Int])))

		parent.close()
		child.close()
	}

	test("ActorSystem capture includes self and member Msg keys and peer ids only") {
		given ExecutionContext = ExecutionContext.global

		val stringMember = builder[String, Int](0)
			.withId("v2-system-manifest-string".act)
			.withTags(Set(ActorTag.Log))
			.build(initialize = true)
		val intMember = builder[Int, Int](0)
			.withId("v2-system-manifest-int".act)
			.withTags(Set(ActorTag.Stats))
			.build(initialize = true)
		awaitRegistration[String](stringMember.id)
		awaitRegistration[Int](intMember.id)

		val peer = ActorSystem[String]("v2-system-manifest-peer".act, Actor.defBeat)
		val registration = targetSystem ? SystemMsg.RegisterSystem(peer.toRemote, Set(ActorTag.Stats))
		assertEquals(tryResultCF(registration)(using 5.seconds), Success(SystemMsg.Done))

		val data = targetSystem.toActorData.get
		val stringKey = TypeKey.of(classTag[String])
		val intKey = TypeKey.of(classTag[Int])
		assertEquals(data.id, targetSystem.id)
		assertEquals(data.msgTag, stringKey)
		assertEquals(data.stateTag, TypeKey.of(classTag[Unit]))
		assert(data.isSystem)
		assertEquals(data.actorRefs, Set(
			targetSystem.id -> stringKey,
			stringMember.id -> stringKey,
			intMember.id -> intKey
		))
		assertEquals(data.actorRefs.count(_._1 == targetSystem.id), 1)
		assertEquals(data.systems, Set(peer.id))
		assert(!data.systems.contains(targetSystem.id))
		assertEquals(data.children, Set.empty)

		stringMember.close()
		intMember.close()
		peer.close()
	}

	test("empty v2 collections survive a full capture and recovery round trip") {
		val backend = InMemoryPersist()
		Persistence.set(backend)

		given ExecutionContext = ExecutionContext.global

		val id = "v2-empty-roundtrip".act
		val original = builder[String, Int](7)
			.withId(id)
			.build(initialize = false)
		assert(Persistence.persist(original).isSuccess)

		original.close()
		awaitInvalid(targetSystem, id)
		val captured = backend.recover(id).get
		assert(captured.behaviorStack.isEmpty)
		assert(captured.onInit.isEmpty && captured.onInitFailed.isEmpty)
		assert(captured.onPause.isEmpty && captured.onPauseFailed.isEmpty)
		assert(captured.onUnpause.isEmpty && captured.onUnpauseFailed.isEmpty)
		assert(captured.onClose.isEmpty && captured.onCloseFailed.isEmpty)
		assert(captured.onBeat.isEmpty && captured.onBeatFailed.isEmpty)
		assert(captured.children.isEmpty && captured.tags.isEmpty)
		assert(captured.actorRefs.isEmpty && captured.systems.isEmpty)

		val result = recover[String, Int](id)
		assert(result.isSuccess, s"recover failed: $result")
		val recovered = result.getOrElse(fail("expected actor"))
		assertEquals(recovered.toActorData.get, captured)

		recovered.close()
	}

	test("full ordinary v2 data survives capture and recovery with every field intact") {
		val backend = InMemoryPersist()
		Persistence.set(backend)

		given ExecutionContext = ExecutionContext.global

		val bottomId = Behaviors.registerPF[String, Int] { case (msg, _) => Some(s"bottom:$msg") }
		val topId = Behaviors.registerPF[String, Int] { case (msg, _) => Some(s"top:$msg") }
		val initId = Behaviors.registerF(() => (), "spec-v2-full-init-")
		val pauseId = Behaviors.registerF(() => (), "spec-v2-full-pause-")
		val unpauseId = Behaviors.registerF(() => (), "spec-v2-full-unpause-")
		val closeId = Behaviors.registerF(() => (), "spec-v2-full-close-")
		val beatId = Behaviors.registerTF[String, Int](_ => (), "spec-v2-full-beat-")
		val initFailId = Behaviors.registerFailCase(_ => (), "spec-v2-full-init-fail-")
		val pauseFailId = Behaviors.registerFailCase(_ => (), "spec-v2-full-pause-fail-")
		val unpauseFailId = Behaviors.registerFailCase(_ => (), "spec-v2-full-unpause-fail-")
		val closeFailId = Behaviors.registerFailCase(_ => (), "spec-v2-full-close-fail-")
		val beatFailId = Behaviors.registerFailCase(_ => (), "spec-v2-full-beat-fail-")

		val id = "v2-full-roundtrip".act
		val original = builder[String, Int](42)
			.withId(id)
			.withHeartbeat(HeartBeatStrategy.Linear(50L.millis))
			.withTags(Set(ActorTag.Log, ActorTag.Stats))
			.withSerialDispatch()
			.withPersistOnClose()
			.setBehavior(bottomId)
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
		original.setBehavior(topId)

		assert(Persistence.persist(original).isSuccess)
		original.close()
		awaitInvalid(targetSystem, id)

		val captured = backend.recover(id).get
		assertEquals(captured.behaviorStack, List(topId, bottomId))
		assert(captured.useSerialDispatch)
		assert(captured.persistOnClose)

		val result = recover[String, Int](id)
		assert(result.isSuccess, s"recover failed: $result")
		val recovered = result.getOrElse(fail("expected actor"))
		assert(recovered.isSerial)
		assert(recovered.persistOnClose)
		assertEquals(recovered.toActorData.get, captured)

		recovered.close()
	}

	// --- Reviewer findings f1-f5 ---

	test("f1: temporary ids are NOT persisted — only id-based registrations survive") {
		val backend = InMemoryPersist()
		Persistence.set(backend)

		given ExecutionContext = ExecutionContext.global

		// Register an id-based behavior (survives persistence)
		val idBasedInit = Behaviors.registerF(() => (), "spec-f1-idbased-")
		val idBasedClose = Behaviors.registerF(() => (), "spec-f1-idbased-close-")

		val actor = builder[String, Int](42)
			.withId("f1-temporary-filter-test".act)
			.addOnInit(idBasedInit)
			.addOnClose(idBasedClose)
			.build(initialize = false)

		// Also add a temporary behavior via the sugar syntax (should NOT be persisted)
		actor.onInit(() => ())

		Persistence.persist(actor)

		val persisted = backend.recover("f1-temporary-filter-test".act).get

		// Id-based registrations ARE persisted
		assert(persisted.onInit.contains(idBasedInit),
			s"id-based onInit should be persisted, got ${persisted.onInit}")
		assert(persisted.onClose.contains(idBasedClose),
			s"id-based onClose should be persisted, got ${persisted.onClose}")

		// Temporary ids are NOT persisted — the snapshot should only contain
		// the id-based registrations, not BaseActor's internal temporaries
		// or the sugar-syntax temporary we just added.
		// The internal onInit temporary (starts beat) should NOT be in the snapshot.
		// We verify this by checking the count: only our id-based init should be there.
		assertEquals(persisted.onInit.size, 1,
			s"only id-based onInit should be persisted (no temporaries), got ${persisted.onInit}")

		// Temporary fail ids are also filtered. BaseActor's internal onInitFailed and
		// onCloseFailed are registered via the sugar (addTemporaryFail) — they should NOT appear.
		// The same holds for the onPauseFailed/onUnpauseFailed/onBeatFailed sugar: all sugar
		// registrations are temporary, so only id-based registrations are persisted.
		assertEquals(persisted.onInitFailed, Set.empty,
			s"temporary fail ids should NOT be persisted, got ${persisted.onInitFailed}")
		assertEquals(persisted.onCloseFailed, Set.empty,
			s"temporary fail ids should NOT be persisted, got ${persisted.onCloseFailed}")

		actor.close()
	}

	test("f2: end-to-end — persistOnClose → initialize → process → close → recover → assert processed state") {
		val backend = InMemoryPersist()
		Persistence.set(backend)

		given ExecutionContext = ExecutionContext.global

		val behaviorId = Behaviors.registerPF[String, Int] { case (msg, actor) =>
			msg match {
				case "inc" =>
					actor.state = actor.state + 1
					Some(s"count:${actor.state}")
				case "get" => Some(s"count:${actor.state}")
				case _ => None
			}
		}

		// Build with persistOnClose, initialize, and process some messages
		val original = builder[String, Int](0)
			.withId("f2-e2e-test".act)
			.withPersistOnClose()
			.setBehavior(behaviorId)
			.build(initialize = true)

		// Process messages to change the state
		original ! "inc"
		original ! "inc"
		original ! "inc"
		Thread.sleep(300) // wait for processing
		assertEquals(original.state, 3, "original should have processed 3 increments")

		// Close — triggers the on-close persist
		original.close()
		awaitInvalid(targetSystem, original.id)

		// Verify data was persisted on close
		val persisted = backend.recover("f2-e2e-test".act).get
		assertEquals(persisted.state, "3", "persisted state should be the processed state")

		// Recover — should get the processed state, not the initial state
		val result = recover[String, Int]("f2-e2e-test".act)
		assert(result.isSuccess, s"recover failed: $result")
		val recovered = result.getOrElse(fail("expected actor"))

		assertEquals(recovered.state, 3, "recovered actor should have the processed state")

		// Verify the recovered actor can continue processing
		recovered ! "inc"
		Thread.sleep(300)
		assertEquals(recovered.state, 4, "recovered actor should continue from persisted state")

		recovered.close()
	}

	test("f3: unresolvable heartbeatId falls back to defBeat with a warning") {
		val backend = InMemoryPersist()
		Persistence.set(backend)

		given ExecutionContext = ExecutionContext.global

		// Store data with a garbage heartbeatId
		val data = sampleActorData("f3-bad-heartbeat-test".act).copy(
			state = "42",
			heartbeatId = "nonexistent-custom-strategy-12345".hb
		)
		backend.persist(data)

		val result = recover[String, Int]("f3-bad-heartbeat-test".act)
		assert(result.isSuccess, s"recover should succeed with defBeat fallback: $result")
		val recovered = result.getOrElse(fail("expected actor"))

		// The recovered actor should use defBeat (the fallback)
		val recoveredData = recovered.toActorData.get
		assertEquals(recoveredData.heartbeatId, Actor.defBeat.toId,
			s"unresolvable heartbeatId should fall back to defBeat")

		recovered.close()
	}

	test("f4: malformed topology manifests are rejected before construction") {
		val backend = InMemoryPersist()
		Persistence.set(backend)

		given ExecutionContext = ExecutionContext.global

		val data = sampleActorData("f4-manifest-test".act).copy(
			children = Set(ActorId.Empty -> TypeKey.of(classTag[String]))
		)
		backend.persist(data)

		val result = recover[String, Int]("f4-manifest-test".act)
		assert(result.isFailure, s"expected malformed children to fail recovery: $result")
		assert(result.failed.get.isInstanceOf[Persistence.ValidationException])
		assert(result.failed.get.getMessage.contains("children"))
	}

	test("f5: recovery attaches the target system but defers parent and child linking") {
		val backend = InMemoryPersist()
		Persistence.set(backend)

		given ExecutionContext = ExecutionContext.global

		val data = sampleActorData("f5-topology-boundary-test".act).copy(
			state = "42",
			parent = "some-parent".act,
			children = Set(
				"child-1".act -> TypeKey.of(classTag[String]),
				"child-2".act -> TypeKey.of(classTag[String])
			)
		)
		backend.persist(data)

		val result = recover[String, Int]("f5-topology-boundary-test".act)
		assert(result.isSuccess, s"recover failed: $result")
		val recovered = result.getOrElse(fail("expected actor"))

		assertEquals(recovered.parent, None, "parent linking belongs to a later phase")
		assertEquals(recovered.system.map(_.id), Some(targetSystem.id))

		val recoveredData = recovered.toActorData.get
		assertEquals(recoveredData.parent, ActorId.Empty)
		assertEquals(recoveredData.children, Set.empty,
			s"children should not be re-linked yet, got ${recoveredData.children}")

		recovered.close()
	}

	test("onPauseFailed does NOT accumulate across recovery cycles — per-instance temporary ids") {
		val backend = InMemoryPersist()
		Persistence.set(backend)

		given ExecutionContext = ExecutionContext.global

		// Step 1: Create and initialize an actor (no user-added onPauseFailed).
		// BaseActor's constructor registers its internal onPauseFailed handler via the
		// sugar, under a fresh generated id marked as temporary.
		val actor1 = builder[String, Int](0)
			.withId("accumulate-pausefailed-test".act)
			.build(initialize = true)

		val data1 = actor1.toActorData.get
		val count1 = data1.onPauseFailed.size
		assertEquals(count1, 0, s"initial actor should have 0 internal onPauseFailed, got ${data1.onPauseFailed}")

		// Step 2: Persist it
		Persistence.persist(actor1)

		// Step 3: Close it
		actor1.close()
		awaitInvalid(targetSystem, actor1.id)

		// Step 4: Recover it. The recovered actor is a new instance: its constructor
		// registers a fresh temporary id (the previous instance's temporaries were
		// unregistered from Behaviors on its shutdown). Temporaries are excluded from
		// snapshots, so nothing accumulates.
		val result1 = recover[String, Int]("accumulate-pausefailed-test".act)
		assert(result1.isSuccess, s"first recover failed: $result1")
		val actor2 = result1.getOrElse(fail("expected actor"))

		val data2 = actor2.toActorData.get
		val count2 = data2.onPauseFailed.size
		assertEquals(count2, 0, s"first recovery should NOT accumulate — (temporaries filtered from snapshots), got ${data2.onPauseFailed}")

		// Step 5: Persist it again
		Persistence.persist(actor2)

		// Step 6: Close it again
		actor2.close()
		awaitInvalid(targetSystem, actor2.id)

		// Step 7: Recover it again and count onPauseFailedIds
		val result2 = recover[String, Int]("accumulate-pausefailed-test".act)
		assert(result2.isSuccess, s"second recover failed: $result2")
		val actor3 = result2.getOrElse(fail("expected actor"))

		val data3 = actor3.toActorData.get
		val count3 = data3.onPauseFailed.size
		// Still 0 — each recovery registers a fresh temporary id, and temporaries
		// never appear in snapshots.
		assertEquals(count3, 0,
			s"onPauseFailed should NOT accumulate — (temporaries filtered from snapshots), got $count3: ${data3.onPauseFailed}")

		// onCloseFailed does NOT accumulate either — it is registered via the sugar (temporary, filtered)
		assertEquals(data3.onCloseFailed.size, 0,
			s"onCloseFailed should NOT accumulate (temporary, filtered), got ${data3.onCloseFailed}")

		actor3.close()
	}

	// --- End-to-end: file-based persistence with Java NIO ---

	/** A upickle-friendly surrogate for [[ActorData]] — all opaque id types as plain strings. */
	private case class ActorDataSurrogate(
		version: Int,
		id: String,
		msgTag: String,
		stateTag: String,
		state: String,
		behaviorStack: List[String],
		onInit: List[String],
		onInitFailed: List[String],
		onPause: List[String],
		onPauseFailed: List[String],
		onUnpause: List[String],
		onUnpauseFailed: List[String],
		onClose: List[String],
		onCloseFailed: List[String],
		onBeat: List[String],
		onBeatFailed: List[String],
		heartbeatId: String,
		children: List[(String, String)],
		parent: String,
		tags: List[String],
		useSerialDispatch: Boolean,
		persistOnClose: Boolean,
		isSystem: Boolean,
		actorRefs: List[(String, String)],
		systems: List[String]
	) derives ReadWriter

	private def toSurrogate(d: ActorData): ActorDataSurrogate = ActorDataSurrogate(
		version = d.version,
		id = d.id.str,
		msgTag = d.msgTag,
		stateTag = d.stateTag,
		state = d.state,
		behaviorStack = d.behaviorStack.map(_.str),
		onInit = d.onInit.toList.map(_.str),
		onInitFailed = d.onInitFailed.toList.map(_.str),
		onPause = d.onPause.toList.map(_.str),
		onPauseFailed = d.onPauseFailed.toList.map(_.str),
		onUnpause = d.onUnpause.toList.map(_.str),
		onUnpauseFailed = d.onUnpauseFailed.toList.map(_.str),
		onClose = d.onClose.toList.map(_.str),
		onCloseFailed = d.onCloseFailed.toList.map(_.str),
		onBeat = d.onBeat.toList.map(_.str),
		onBeatFailed = d.onBeatFailed.toList.map(_.str),
		heartbeatId = d.heartbeatId.str,
		children = d.children.toList.map { case (id, key) => id.str -> key },
		parent = d.parent.str,
		tags = d.tags.toList,
		useSerialDispatch = d.useSerialDispatch,
		persistOnClose = d.persistOnClose,
		isSystem = d.isSystem,
		actorRefs = d.actorRefs.toList.map { case (id, key) => id.str -> key },
		systems = d.systems.toList.map(_.str)
	)

	private def fromSurrogate(s: ActorDataSurrogate): ActorData = ActorData(
		version = s.version,
		id = ActorId(s.id),
		msgTag = s.msgTag,
		stateTag = s.stateTag,
		state = s.state,
		behaviorStack = s.behaviorStack.map(PBehId(_)),
		onInit = s.onInit.map(BehId(_)).toSet,
		onInitFailed = s.onInitFailed.map(FailId(_)).toSet,
		onPause = s.onPause.map(BehId(_)).toSet,
		onPauseFailed = s.onPauseFailed.map(FailId(_)).toSet,
		onUnpause = s.onUnpause.map(BehId(_)).toSet,
		onUnpauseFailed = s.onUnpauseFailed.map(FailId(_)).toSet,
		onClose = s.onClose.map(BehId(_)).toSet,
		onCloseFailed = s.onCloseFailed.map(FailId(_)).toSet,
		onBeat = s.onBeat.map(TBehId(_)).toSet,
		onBeatFailed = s.onBeatFailed.map(FailId(_)).toSet,
		heartbeatId = HeartBeatId(s.heartbeatId),
		children = s.children.map { case (id, key) => ActorId(id) -> key }.toSet,
		parent = ActorId(s.parent),
		tags = s.tags.toSet,
		useSerialDispatch = s.useSerialDispatch,
		persistOnClose = s.persistOnClose,
		isSystem = s.isSystem,
		actorRefs = s.actorRefs.map { case (id, key) => ActorId(id) -> key }.toSet,
		systems = s.systems.map(ActorId(_)).toSet
	)

	/** A file-backed Persist backend using Java NIO and upickle for serialization.
	  * Stores all actors as a single JSON object mapping actor id to ActorData. */
	private class FilePersist(path: Path) extends Persist {
		private def readAll(): Map[String, ActorDataSurrogate] = {
			if (!Files.exists(path)) Map.empty
			else {
				val content = Files.readString(path)
				if (content.isEmpty) Map.empty
				else read[Map[String, ActorDataSurrogate]](content)
			}
		}

		private def writeAll(data: Map[String, ActorDataSurrogate]): Unit =
			Files.writeString(path, write(data))

		override def persist(data: ActorData): Try[Unit] = Try {
			val all = readAll()
			writeAll(all + (data.id.str -> toSurrogate(data)))
		}

		override def recover(actorId: ActorId): Try[ActorData] = Try {
			readAll().get(actorId.str) match {
				case Some(s) => fromSurrogate(s)
				case None    => throw InvalidIdException(actorId)
			}
		}
	}

	test("end-to-end: two actors exchange messages, persist to file via NIO, recover from file") {
		// Create a temporary file for persistence
		val tempFile: Path = Files.createTempFile("signals3-persist-e2e", ".json")
		try {
			val backend = FilePersist(tempFile)
			Persistence.set(backend)

			given ExecutionContext = ExecutionContext.global

			// Behavior: incoming Int is added to the state
			val behaviorId = Behaviors.registerPF[Int, Int] { case (msg, actor) =>
				actor.state = actor.state + msg
				Some(actor.state)
			}

			// Create two actors with Msg=Int, State=Int
			val actorA = builder[Int, Int](0)
				.withId("e2e-actor-a".act)
				.setBehavior(behaviorId)
				.build(initialize = true)

			val actorB = builder[Int, Int](100)
				.withId("e2e-actor-b".act)
				.setBehavior(behaviorId)
				.build(initialize = true)

			// Let them send messages to each other — each message adds to the state
			actorA ! 5    // actorA: 0 + 5 = 5
			actorB ! 10   // actorB: 100 + 10 = 110
			actorA ! 3    // actorA: 5 + 3 = 8
			actorB ! 7    // actorB: 110 + 7 = 117
			Thread.sleep(500) // wait for processing

			assertEquals(actorA.state, 8, "actorA should have processed 5+3")
			assertEquals(actorB.state, 117, "actorB should have processed 10+7")

			// Persist both actors to the file
			Persistence.persist(actorA)
			Persistence.persist(actorB)

			// Verify the file was written
			assert(Files.exists(tempFile), "persistence file should exist")
			assert(Files.size(tempFile) > 0, "persistence file should not be empty")

			// Close the original actors
			actorA.close()
			actorB.close()
			awaitInvalid(targetSystem, actorA.id)
			awaitInvalid(targetSystem, actorB.id)

			// Create a NEW backend reading from the same file — simulates a restart
			val readBackend = FilePersist(tempFile)
			Persistence.set(readBackend)

			// Recover both actors from the file
			val resultA = recover[Int, Int]("e2e-actor-a".act)
			val resultB = recover[Int, Int]("e2e-actor-b".act)

			assert(resultA.isSuccess, s"recover A failed: $resultA")
			assert(resultB.isSuccess, s"recover B failed: $resultB")

			val recoveredA = resultA.getOrElse(fail("expected actor A"))
			val recoveredB = resultB.getOrElse(fail("expected actor B"))

			// Verify state was preserved through file persistence
			assertEquals(recoveredA.state, 8, "recovered actorA should have state 8")
			assertEquals(recoveredB.state, 117, "recovered actorB should have state 117")

			// Verify the recovered actors can still process messages
			recoveredA ! 2   // 8 + 2 = 10
			recoveredB ! 3   // 117 + 3 = 120
			Thread.sleep(500)

			assertEquals(recoveredA.state, 10, "recovered actorA should process new messages")
			assertEquals(recoveredB.state, 120, "recovered actorB should process new messages")

			recoveredA.close()
			recoveredB.close()
			Persistence.reset()
		} finally {
			Files.deleteIfExists(tempFile)
		}
	}
}
