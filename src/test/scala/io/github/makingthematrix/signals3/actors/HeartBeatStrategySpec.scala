package io.github.makingthematrix.signals3.actors

import HeartBeatStrategy.*
import HeartBeatId.*
import munit.FunSuite
import scala.concurrent.duration.*

/**
 * Unit tests for [[HeartBeatStrategy]]: the registry operations (register, get, unregister,
 * isRegistered, duplicate rejection) and the serialization round-trip of [[HeartBeatStrategy.idOf]]
 * and [[HeartBeatStrategy.strategyOf]] for both the simple strategies (Linear, Reactive — serialized
 * directly) and the custom ones (CustomLinear, CustomReactive — resolved through the registry).
 *
 * All registry ids are unique to their test (the registry is a JVM-global singleton shared
 * across parallel suites) and unregistered at the end of the test that registered them.
 */
class HeartBeatStrategySpec extends FunSuite {

	// A custom strategy fixture: the same function reference must resolve to the same id.
	private val customInterval: () => FiniteDuration = () => 42.millis
	private val customStrategy: CustomLinear = CustomLinear(customInterval, 3.seconds)

	private def cleanup(ids: HeartBeatId*): Unit = ids.foreach(HeartBeatStrategy.unregister)

	// --- Registry operations ---

	test("register and get a custom strategy") {
		val id = "spec-heartbeats-register-get".hb
		assert(HeartBeatStrategy.register(id, customStrategy), "first registration should succeed")
		assertEquals(HeartBeatStrategy.get(id), Some(customStrategy))
		cleanup(id)
	}

	test("duplicate id registration is rejected and keeps the original") {
		val id = "spec-heartbeats-duplicate".hb
		val other: CustomReactive = CustomReactive(_ => 99.millis, 7.seconds)
		assert(HeartBeatStrategy.register(id, customStrategy), "first registration should succeed")
		assert(!HeartBeatStrategy.register(id, other), "second registration with the same id should fail")
		assertEquals(HeartBeatStrategy.get(id), Some(customStrategy), "the original entry must be kept")
		cleanup(id)
	}

	test("unregister removes the strategy and reports the result") {
		val id = "spec-heartbeats-unregister".hb
		assert(HeartBeatStrategy.register(id, customStrategy))
		assert(HeartBeatStrategy.unregister(id), "unregister of a registered id should return true")
		assertEquals(HeartBeatStrategy.get(id), None)
		assert(!HeartBeatStrategy.unregister(id), "unregister of a removed id should return false")
	}

	test("isRegistered reflects the registry state") {
		val id = "spec-heartbeats-isregistered".hb
		assert(!HeartBeatStrategy.isRegistered(id), "id should not be registered initially")
		HeartBeatStrategy.register(id, customStrategy)
		assert(HeartBeatStrategy.isRegistered(id), "id should be registered after register")
		HeartBeatStrategy.unregister(id)
		assert(!HeartBeatStrategy.isRegistered(id), "id should not be registered after unregister")
	}

	// --- idOf: simple strategies serialize directly, bypassing the registry ---

	test("idOf serializes Linear with both durations in milliseconds") {
		val strategy = Linear(100.millis, 5.seconds)
		assertEquals(HeartBeatStrategy.idOf(strategy), "linear:100:5000".hb)
	}

	test("idOf serializes Linear with the default timeout") {
		val strategy = Linear(250.millis)
		assertEquals(HeartBeatStrategy.idOf(strategy), "linear:250:5000".hb)
	}

	test("idOf serializes Reactive with all three durations") {
		val strategy = Reactive(10.millis, 2.seconds, 7.seconds)
		assertEquals(HeartBeatStrategy.idOf(strategy), "reactive:10:2000:7000".hb)
	}

	test("idOf serializes Reactive with the default timeout") {
		val strategy = Reactive(10.millis, 2.seconds)
		assertEquals(HeartBeatStrategy.idOf(strategy), "reactive:10:2000:5000".hb)
	}

	// --- strategyOf: parsing the serialized forms ---

	test("strategyOf parses a Linear serialized form") {
		assertEquals(
			HeartBeatStrategy.strategyOf("linear:100:5000".hb),
			Some(Linear(100.millis, 5.seconds))
		)
	}

	test("strategyOf parses a Reactive serialized form") {
		assertEquals(
			HeartBeatStrategy.strategyOf("reactive:10:2000:7000".hb),
			Some(Reactive(10.millis, 2.seconds, 7.seconds))
		)
	}

	test("strategyOf returns None for a malformed Linear form") {
		assertEquals(HeartBeatStrategy.strategyOf("linear:100".hb), None, "missing timeout field")
		assertEquals(HeartBeatStrategy.strategyOf("linear:100:5000:extra".hb), None, "too many fields")
		assertEquals(HeartBeatStrategy.strategyOf("linear:abc:5000".hb), None, "non-numeric duration")
		assertEquals(HeartBeatStrategy.strategyOf("linear::5000".hb), None, "empty duration")
	}

	test("strategyOf returns None for a malformed Reactive form") {
		assertEquals(HeartBeatStrategy.strategyOf("reactive:10:2000".hb), None, "missing timeout field")
		assertEquals(HeartBeatStrategy.strategyOf("reactive:10:2000:5000:extra".hb), None, "too many fields")
		assertEquals(HeartBeatStrategy.strategyOf("reactive:10:xyz:5000".hb), None, "non-numeric duration")
	}

	test("strategyOf returns None for an empty id") {
		assertEquals(HeartBeatStrategy.strategyOf(HeartBeatId.Empty), None)
	}

	// --- Custom strategies: idOf and strategyOf through the registry ---

	test("idOf resolves a registered custom strategy to its registry id") {
		val id = "spec-heartbeats-custom-idof".hb
		HeartBeatStrategy.register(id, customStrategy)
		assertEquals(HeartBeatStrategy.idOf(customStrategy), id)
		cleanup(id)
	}

	test("idOf returns empty string for an unregistered custom strategy") {
		val unregistered = CustomLinear(() => 1.second, 2.seconds)
		assertEquals(HeartBeatStrategy.idOf(unregistered).str, "", "unregistered custom strategy should give empty id")
	}

	test("strategyOf resolves a registry id to the custom strategy") {
		val id = "spec-heartbeats-custom-strategyof".hb
		HeartBeatStrategy.register(id, customStrategy)
		assertEquals(HeartBeatStrategy.strategyOf(id), Some(customStrategy))
		cleanup(id)
	}

	test("strategyOf returns None for an unregistered non-serialized id") {
		assertEquals(HeartBeatStrategy.strategyOf("spec-heartbeats-nonexistent".hb), None)
	}

	// --- register(strategy): generated-id overload ---

	test("register(strategy) generates an id with the custom-linear prefix") {
		val strategy = CustomLinear(() => 77.millis, 2.seconds)
		val id = HeartBeatStrategy.register(strategy)
		assert(id.startsWith("custom-linear-"), s"generated id '$id' should start with 'custom-linear-'")
		assert(HeartBeatStrategy.isRegistered(id), "the generated id should be registered")
		assertEquals(HeartBeatStrategy.get(id), Some(strategy))
		cleanup(id)
	}

	test("register(strategy) generates an id with the custom-reactive prefix") {
		val strategy = CustomReactive(_ => 33.millis, 1.second)
		val id = HeartBeatStrategy.register(strategy)
		assert(id.startsWith("custom-reactive-"), s"generated id '$id' should start with 'custom-reactive-'")
		assertEquals(HeartBeatStrategy.get(id), Some(strategy))
		cleanup(id)
	}

	test("register(strategy) is idempotent for custom strategies") {
		val strategy = CustomLinear(() => 55.millis, 1.second)
		val id1 = HeartBeatStrategy.register(strategy)
		val id2 = HeartBeatStrategy.register(strategy)
		assertEquals(id1, id2, "second registration should return the same id")
		cleanup(id1)
	}

	test("register(strategy) assigns distinct ids to distinct custom strategies") {
		// Regression test: generateId must produce a unique id per strategy, not a constant.
		// A constant id would silently overwrite the previous entry in the registry.
		val s1 = CustomLinear(() => 100.millis)
		val s2 = CustomLinear(() => 200.millis) // different function reference → different strategy
		val id1 = HeartBeatStrategy.register(s1)
		val id2 = HeartBeatStrategy.register(s2)
		assert(id1 != id2, s"distinct strategies must get distinct ids, both got '$id1'")
		assertEquals(HeartBeatStrategy.get(id1), Some(s1), "first strategy must still be retrievable")
		assertEquals(HeartBeatStrategy.get(id2), Some(s2), "second strategy must be retrievable")
		cleanup(id1, id2)
	}

	test("register(strategy) returns the serialized form for Linear without touching the registry") {
		val strategy = Linear(100.millis, 5.seconds)
		val id = HeartBeatStrategy.register(strategy)
		assertEquals(id, "linear:100:5000".hb)
		assertEquals(HeartBeatStrategy.get(id), None, "Linear should not be put in the registry")
	}

	test("register(strategy) returns the serialized form for Reactive without touching the registry") {
		val strategy = Reactive(10.millis, 2.seconds)
		val id = HeartBeatStrategy.register(strategy)
		assertEquals(id, "reactive:10:2000:5000".hb)
		assertEquals(HeartBeatStrategy.get(id), None, "Reactive should not be put in the registry")
	}

	test("register(strategy) followed by strategyOf round-trips for custom strategies") {
		val strategy = CustomLinear(customInterval, 3.seconds)
		val id = HeartBeatStrategy.register(strategy)
		assertEquals(HeartBeatStrategy.strategyOf(id), Some(strategy))
		cleanup(id)
	}

	// --- Round-trip: idOf then strategyOf returns the original strategy ---

	test("Linear round-trips through idOf and strategyOf") {
		val strategy = Linear(333.millis, 9.seconds)
		assertEquals(HeartBeatStrategy.strategyOf(HeartBeatStrategy.idOf(strategy)), Some(strategy))
	}

	test("Reactive round-trips through idOf and strategyOf") {
		val strategy = Reactive(5.millis, 1.second, 3.seconds)
		assertEquals(HeartBeatStrategy.strategyOf(HeartBeatStrategy.idOf(strategy)), Some(strategy))
	}

	test("registered CustomLinear round-trips through idOf and strategyOf") {
		val id = "spec-heartbeats-roundtrip-custom-linear".hb
		HeartBeatStrategy.register(id, customStrategy)
		assertEquals(HeartBeatStrategy.strategyOf(HeartBeatStrategy.idOf(customStrategy)), Some(customStrategy))
		cleanup(id)
	}

	test("registered CustomReactive round-trips through idOf and strategyOf") {
		val id = "spec-heartbeats-roundtrip-custom-reactive".hb
		val strategy: CustomReactive = CustomReactive(hasMsg => if hasMsg then 10.millis else 1.second, 4.seconds)
		HeartBeatStrategy.register(id, strategy)
		assertEquals(HeartBeatStrategy.strategyOf(HeartBeatStrategy.idOf(strategy)), Some(strategy))
		cleanup(id)
	}

	// --- Edge cases ---

	test("idOf distinguishes two custom strategies with different function references") {
		val id1 = "spec-heartbeats-distinct-1".hb
		val id2 = "spec-heartbeats-distinct-2".hb
		val s1: CustomLinear = CustomLinear(() => 100.millis)
		val s2: CustomLinear = CustomLinear(() => 100.millis) // same behavior, different function reference
		HeartBeatStrategy.register(id1, s1)
		HeartBeatStrategy.register(id2, s2)
		assertEquals(HeartBeatStrategy.idOf(s1), id1)
		assertEquals(HeartBeatStrategy.idOf(s2), id2)
		cleanup(id1, id2)
	}

	test("register refuses ids that collide with serialized-form prefixes") {
		// A custom strategy registered under an id that looks like a serialized form would be
		// silently replaced by a parsed Linear/Reactive on recovery. register refuses such ids.
		assert(!HeartBeatStrategy.register("linear:100:5000".hb, customStrategy),
			"registration with a 'linear:' prefix should be refused")
		assert(!HeartBeatStrategy.register("reactive:10:2000:5000".hb, customStrategy),
			"registration with a 'reactive:' prefix should be refused")
		assertEquals(HeartBeatStrategy.get("linear:100:5000".hb), None, "nothing should be registered")
		// The serialized form still parses correctly — it was never in the registry.
		assertEquals(
			HeartBeatStrategy.strategyOf("linear:100:5000".hb),
			Some(Linear(100.millis, 5.seconds))
		)
	}

	test("zero and negative durations round-trip") {
		val zero = Linear(0.millis, 0.millis)
		assertEquals(HeartBeatStrategy.strategyOf(HeartBeatStrategy.idOf(zero)), Some(zero))
		val negative = Linear(-(100.millis), 5.seconds)
		assertEquals(HeartBeatStrategy.strategyOf(HeartBeatStrategy.idOf(negative)), Some(negative))
	}
}
