package io.github.makingthematrix.signals3.actors

import HeartBeatStrategy.*
import HeartBeatId.*
import munit.FunSuite
import scala.concurrent.duration.*

/**
 * Unit tests for [[HeartBeats]]: the registry operations (register, get, unregister,
 * isRegistered, duplicate rejection) and the serialization round-trip of [[HeartBeats.idOf]]
 * and [[HeartBeats.strategyOf]] for both the simple strategies (Linear, Reactive — serialized
 * directly) and the custom ones (CustomLinear, CustomReactive — resolved through the registry).
 *
 * All registry ids are unique to their test (the registry is a JVM-global singleton shared
 * across parallel suites) and unregistered at the end of the test that registered them.
 */
class HeartBeatsSpec extends FunSuite {

	// A custom strategy fixture: the same function reference must resolve to the same id.
	private val customInterval: () => FiniteDuration = () => 42.millis
	private val customStrategy: CustomLinear = CustomLinear(customInterval, 3.seconds)

	private def cleanup(ids: HeartBeatId*): Unit = ids.foreach(HeartBeats.unregister)

	// --- Registry operations ---

	test("register and get a custom strategy") {
		val id = "spec-heartbeats-register-get".hb
		assert(HeartBeats.register(id, customStrategy), "first registration should succeed")
		assertEquals(HeartBeats.get(id), Some(customStrategy))
		cleanup(id)
	}

	test("duplicate id registration is rejected and keeps the original") {
		val id = "spec-heartbeats-duplicate".hb
		val other: CustomReactive = CustomReactive(_ => 99.millis, 7.seconds)
		assert(HeartBeats.register(id, customStrategy), "first registration should succeed")
		assert(!HeartBeats.register(id, other), "second registration with the same id should fail")
		assertEquals(HeartBeats.get(id), Some(customStrategy), "the original entry must be kept")
		cleanup(id)
	}

	test("unregister removes the strategy and reports the result") {
		val id = "spec-heartbeats-unregister".hb
		assert(HeartBeats.register(id, customStrategy))
		assert(HeartBeats.unregister(id), "unregister of a registered id should return true")
		assertEquals(HeartBeats.get(id), None)
		assert(!HeartBeats.unregister(id), "unregister of a removed id should return false")
	}

	test("isRegistered reflects the registry state") {
		val id = "spec-heartbeats-isregistered".hb
		assert(!HeartBeats.isRegistered(id), "id should not be registered initially")
		HeartBeats.register(id, customStrategy)
		assert(HeartBeats.isRegistered(id), "id should be registered after register")
		HeartBeats.unregister(id)
		assert(!HeartBeats.isRegistered(id), "id should not be registered after unregister")
	}

	// --- idOf: simple strategies serialize directly, bypassing the registry ---

	test("idOf serializes Linear with both durations in milliseconds") {
		val strategy = Linear(100.millis, 5.seconds)
		assertEquals(HeartBeats.idOf(strategy), "linear:100:5000".hb)
	}

	test("idOf serializes Linear with the default timeout") {
		val strategy = Linear(250.millis)
		assertEquals(HeartBeats.idOf(strategy), "linear:250:5000".hb)
	}

	test("idOf serializes Reactive with all three durations") {
		val strategy = Reactive(10.millis, 2.seconds, 7.seconds)
		assertEquals(HeartBeats.idOf(strategy), "reactive:10:2000:7000".hb)
	}

	test("idOf serializes Reactive with the default timeout") {
		val strategy = Reactive(10.millis, 2.seconds)
		assertEquals(HeartBeats.idOf(strategy), "reactive:10:2000:5000".hb)
	}

	// --- strategyOf: parsing the serialized forms ---

	test("strategyOf parses a Linear serialized form") {
		assertEquals(
			HeartBeats.strategyOf("linear:100:5000".hb),
			Some(Linear(100.millis, 5.seconds))
		)
	}

	test("strategyOf parses a Reactive serialized form") {
		assertEquals(
			HeartBeats.strategyOf("reactive:10:2000:7000".hb),
			Some(Reactive(10.millis, 2.seconds, 7.seconds))
		)
	}

	test("strategyOf returns None for a malformed Linear form") {
		assertEquals(HeartBeats.strategyOf("linear:100".hb), None, "missing timeout field")
		assertEquals(HeartBeats.strategyOf("linear:100:5000:extra".hb), None, "too many fields")
		assertEquals(HeartBeats.strategyOf("linear:abc:5000".hb), None, "non-numeric duration")
		assertEquals(HeartBeats.strategyOf("linear::5000".hb), None, "empty duration")
	}

	test("strategyOf returns None for a malformed Reactive form") {
		assertEquals(HeartBeats.strategyOf("reactive:10:2000".hb), None, "missing timeout field")
		assertEquals(HeartBeats.strategyOf("reactive:10:2000:5000:extra".hb), None, "too many fields")
		assertEquals(HeartBeats.strategyOf("reactive:10:xyz:5000".hb), None, "non-numeric duration")
	}

	test("strategyOf returns None for an empty id") {
		assertEquals(HeartBeats.strategyOf(HeartBeatId.Empty), None)
	}

	// --- Custom strategies: idOf and strategyOf through the registry ---

	test("idOf resolves a registered custom strategy to its registry id") {
		val id = "spec-heartbeats-custom-idof".hb
		HeartBeats.register(id, customStrategy)
		assertEquals(HeartBeats.idOf(customStrategy), id)
		cleanup(id)
	}

	test("idOf returns empty string for an unregistered custom strategy") {
		val unregistered = CustomLinear(() => 1.second, 2.seconds)
		assertEquals(HeartBeats.idOf(unregistered).str, "", "unregistered custom strategy should give empty id")
	}

	test("strategyOf resolves a registry id to the custom strategy") {
		val id = "spec-heartbeats-custom-strategyof".hb
		HeartBeats.register(id, customStrategy)
		assertEquals(HeartBeats.strategyOf(id), Some(customStrategy))
		cleanup(id)
	}

	test("strategyOf returns None for an unregistered non-serialized id") {
		assertEquals(HeartBeats.strategyOf("spec-heartbeats-nonexistent".hb), None)
	}

	// --- register(strategy): generated-id overload ---

	test("register(strategy) generates an id with the custom-linear prefix") {
		val strategy = CustomLinear(() => 77.millis, 2.seconds)
		val id = HeartBeats.register(strategy)
		assert(id.startsWith("custom-linear-"), s"generated id '$id' should start with 'custom-linear-'")
		assert(HeartBeats.isRegistered(id), "the generated id should be registered")
		assertEquals(HeartBeats.get(id), Some(strategy))
		cleanup(id)
	}

	test("register(strategy) generates an id with the custom-reactive prefix") {
		val strategy = CustomReactive(_ => 33.millis, 1.second)
		val id = HeartBeats.register(strategy)
		assert(id.startsWith("custom-reactive-"), s"generated id '$id' should start with 'custom-reactive-'")
		assertEquals(HeartBeats.get(id), Some(strategy))
		cleanup(id)
	}

	test("register(strategy) is idempotent for custom strategies") {
		val strategy = CustomLinear(() => 55.millis, 1.second)
		val id1 = HeartBeats.register(strategy)
		val id2 = HeartBeats.register(strategy)
		assertEquals(id1, id2, "second registration should return the same id")
		cleanup(id1)
	}

	test("register(strategy) returns the serialized form for Linear without touching the registry") {
		val strategy = Linear(100.millis, 5.seconds)
		val id = HeartBeats.register(strategy)
		assertEquals(id, "linear:100:5000".hb)
		assertEquals(HeartBeats.get(id), None, "Linear should not be put in the registry")
	}

	test("register(strategy) returns the serialized form for Reactive without touching the registry") {
		val strategy = Reactive(10.millis, 2.seconds)
		val id = HeartBeats.register(strategy)
		assertEquals(id, "reactive:10:2000:5000".hb)
		assertEquals(HeartBeats.get(id), None, "Reactive should not be put in the registry")
	}

	test("register(strategy) followed by strategyOf round-trips for custom strategies") {
		val strategy = CustomLinear(customInterval, 3.seconds)
		val id = HeartBeats.register(strategy)
		assertEquals(HeartBeats.strategyOf(id), Some(strategy))
		cleanup(id)
	}

	// --- Round-trip: idOf then strategyOf returns the original strategy ---

	test("Linear round-trips through idOf and strategyOf") {
		val strategy = Linear(333.millis, 9.seconds)
		assertEquals(HeartBeats.strategyOf(HeartBeats.idOf(strategy)), Some(strategy))
	}

	test("Reactive round-trips through idOf and strategyOf") {
		val strategy = Reactive(5.millis, 1.second, 3.seconds)
		assertEquals(HeartBeats.strategyOf(HeartBeats.idOf(strategy)), Some(strategy))
	}

	test("registered CustomLinear round-trips through idOf and strategyOf") {
		val id = "spec-heartbeats-roundtrip-custom-linear".hb
		HeartBeats.register(id, customStrategy)
		assertEquals(HeartBeats.strategyOf(HeartBeats.idOf(customStrategy)), Some(customStrategy))
		cleanup(id)
	}

	test("registered CustomReactive round-trips through idOf and strategyOf") {
		val id = "spec-heartbeats-roundtrip-custom-reactive".hb
		val strategy: CustomReactive = CustomReactive(hasMsg => if hasMsg then 10.millis else 1.second, 4.seconds)
		HeartBeats.register(id, strategy)
		assertEquals(HeartBeats.strategyOf(HeartBeats.idOf(strategy)), Some(strategy))
		cleanup(id)
	}

	// --- Edge cases ---

	test("idOf distinguishes two custom strategies with different function references") {
		val id1 = "spec-heartbeats-distinct-1".hb
		val id2 = "spec-heartbeats-distinct-2".hb
		val s1: CustomLinear = CustomLinear(() => 100.millis)
		val s2: CustomLinear = CustomLinear(() => 100.millis) // same behavior, different function reference
		HeartBeats.register(id1, s1)
		HeartBeats.register(id2, s2)
		assertEquals(HeartBeats.idOf(s1), id1)
		assertEquals(HeartBeats.idOf(s2), id2)
		cleanup(id1, id2)
	}

	test("register refuses ids that collide with serialized-form prefixes") {
		// A custom strategy registered under an id that looks like a serialized form would be
		// silently replaced by a parsed Linear/Reactive on recovery. register refuses such ids.
		assert(!HeartBeats.register("linear:100:5000".hb, customStrategy),
			"registration with a 'linear:' prefix should be refused")
		assert(!HeartBeats.register("reactive:10:2000:5000".hb, customStrategy),
			"registration with a 'reactive:' prefix should be refused")
		assertEquals(HeartBeats.get("linear:100:5000".hb), None, "nothing should be registered")
		// The serialized form still parses correctly — it was never in the registry.
		assertEquals(
			HeartBeats.strategyOf("linear:100:5000".hb),
			Some(Linear(100.millis, 5.seconds))
		)
	}

	test("zero and negative durations round-trip") {
		val zero = Linear(0.millis, 0.millis)
		assertEquals(HeartBeats.strategyOf(HeartBeats.idOf(zero)), Some(zero))
		val negative = Linear(-(100.millis), 5.seconds)
		assertEquals(HeartBeats.strategyOf(HeartBeats.idOf(negative)), Some(negative))
	}
}
