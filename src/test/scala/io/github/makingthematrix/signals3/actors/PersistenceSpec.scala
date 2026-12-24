package io.github.makingthematrix.signals3.actors

import munit.FunSuite
import scala.util.{Success, Try}
import HeartBeatId.*

/**
 * Unit tests for [[Persistence]] (Phase 1): the singleton pattern (`set`, `apply`, `reset`,
 * default no-op backend) and the [[ActorData]] / [[Persist]] / [[Serializer]] type definitions.
 *
 * `Persistence.persist(actor)` and `Persistence.recover(actorId)` are not tested here — they
 * are `???` until Phase 2 and Phase 4 respectively.
 *
 * Each test that depends on the singleton state sets it up explicitly at the start of its own
 * body — no `afterEach` reset, which could wipe another parallel suite's backend mid-flight
 * (see AGENTS.md Testing Notes).
 */
class PersistenceSpec extends FunSuite {

	// --- Test fixtures ---

	/** A minimal in-memory Persist backend for tests. */
	private class InMemoryPersist extends Persist {
		private var stored: Map[String, ActorData] = Map.empty
		override def persist(data: ActorData): Try[Unit] = {
			stored = stored + (data.id -> data)
			Success(())
		}
		override def recover(actorId: String): Try[Option[ActorData]] = Success(stored.get(actorId))
	}

	private def sampleActorData(id: String = "test-actor"): ActorData = ActorData(
		id = id,
		state = "counter:42",
		behaviorStack = List("pbeh-1", "pbeh-2"),
		onInit = Set("beh-init"),
		onPause = Set.empty,
		onUnpause = Set.empty,
		onClose = Set("beh-close"),
		onBeat = Set("tbeh-beat"),
		heartbeatId = "linear:100:5000".hb,
		children = Set("child-1"),
		parent = "parent-1",
		system = "sys-1",
		tags = Set("log", "child"),
		messages = List("msg-1", "msg-2")
	)

	// --- Singleton pattern ---

	test("default backend is a no-op: persist succeeds, recover returns None") {
		Persistence.reset() // ensure default state regardless of test order
		val backend = Persistence()
		assertEquals(backend.persist(sampleActorData()), Success(()))
		assertEquals(backend.recover("any-id"), Success(None))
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
		assertEquals(backend.recover("any-id"), Success(None))
		assertEquals(backend.persist(sampleActorData()), Success(()))
	}

	test("set backend actually stores and recovers data") {
		val mock = InMemoryPersist()
		Persistence.set(mock)
		val data = sampleActorData("actor-42")
		Persistence().persist(data)
		assertEquals(Persistence().recover("actor-42"), Success(Some(data)))
		Persistence.reset()
	}

	// --- ActorData ---

	test("ActorData has version defaulting to 1") {
		assertEquals(sampleActorData().version, 1)
	}

	test("ActorData fields are accessible and correctly typed") {
		val data = sampleActorData()
		assertEquals(data.id, "test-actor")
		assertEquals(data.state, "counter:42")
		assertEquals(data.behaviorStack, List("pbeh-1", "pbeh-2"))
		assertEquals(data.onInit, Set("beh-init"))
		assertEquals(data.onPause, Set.empty)
		assertEquals(data.onUnpause, Set.empty)
		assertEquals(data.onClose, Set("beh-close"))
		assertEquals(data.onBeat, Set("tbeh-beat"))
		assertEquals(data.heartbeatId, "linear:100:5000".hb)
		assertEquals(data.children, Set("child-1"))
		assertEquals(data.parent, "parent-1")
		assertEquals(data.system, "sys-1")
		assertEquals(data.tags, Set("log", "child"))
		assertEquals(data.messages, List("msg-1", "msg-2"))
	}

	test("ActorData uses empty string for absent parent and system") {
		val data = sampleActorData().copy(parent = "", system = "", heartbeatId = HeartBeatId.Empty)
		assertEquals(data.parent, "")
		assertEquals(data.system, "")
		assertEquals(data.heartbeatId, HeartBeatId.Empty)
	}

	// --- Serializer ---

	test("Serializer round-trip with a simple implementation") {
		given Serializer[Int] with {
			def serialize(t: Int): String = t.toString
			def deserialize(s: String): Int = s.toInt
		}
		val ser = summon[Serializer[Int]]
		assertEquals(ser.deserialize(ser.serialize(42)), 42)
		assertEquals(ser.serialize(42), "42")
	}
}
