package io.github.makingthematrix.signals3.priv

import io.github.makingthematrix.signals3.{Behaviors, Logger}
import io.github.makingthematrix.signals3.actors.Utils.CapturingLogger

import java.util.concurrent.atomic.AtomicInteger
import munit.FunSuite

/**
	* Tests of [[BehaviorRegistry]] itself - the machinery behind the five lifecycle events.
	* The registry is exercised directly and synchronously: no actors, no heartbeat, no scheduling -
	* the failure semantics are deterministic here and only timing-dependent in the real events.
	*
	* The behaviors and failure handlers are registered in [[Behaviors]] under generated ids: the
	* registry - and Behaviors - are global to the test JVM, so any explicit ids would have to be
	* unique across the whole suite run.
	*/
class BehaviorRegistrySpec extends FunSuite {

	test("a failing behavior runs every failure handler and fails the run") {
		val r = new BehaviorRegistry("SpecOne")
		val ex = new RuntimeException("boom")
		val ran1 = new AtomicInteger(0)
		val ran2 = new AtomicInteger(0)
		var received: Throwable = null

		r.add { () => throw ex }
		r.addFail { t => received = t; ran1.incrementAndGet() }
		r.addFail { _ => ran2.incrementAndGet() }

		assert(!r.run())
		assertEquals(ran1.get(), 1)
		assertEquals(ran2.get(), 1)
		assert(received eq ex, "the handlers must receive the original exception")
	}

	test("a failing failure handler is reported and does not stop the remaining handlers") {
		val logger = CapturingLogger()
		Logger.set(logger)
		val r = new BehaviorRegistry("SpecTwo")
		val goodRuns = new AtomicInteger(0)

		r.add { () => throw new RuntimeException("behavior boom") }
		r.addFail { _ => throw new RuntimeException("handler boom") } // the broken handler
		r.addFail { _ => goodRuns.incrementAndGet() }

		assert(!r.run())
		// the set of handlers has no iteration order, but whichever order it takes,
		// the throwing handler is reported once and the good handler still runs
		assertEquals(goodRuns.get(), 1)
		assertEquals(logger.all.count(m => m.startsWith("ERROR") && m.contains("failure handler with id")), 1)
		Logger.reset()
	}

	test("a fatal exception propagates, the failure handlers are skipped, and the temporary stays registered") {
		val r = new BehaviorRegistry("SpecThree")
		var failRan = false
		val temporaryRuns = new AtomicInteger(0)

		r.addTemporary { () => temporaryRuns.incrementAndGet() }
		val fatalId = r.add { () => throw new OutOfMemoryError("fatal boom") }
		r.addFail { _ => failRan = true }

		val caught = try { r.run(); None } catch { case t: OutOfMemoryError => Some(t) }
		assert(caught.isDefined, "a fatal from a behavior must propagate out of run")
		assert(!failRan, "the failure handlers must not run for a fatal")
		// the temporary may or may not have run before the fatal hit - the set of behaviors has no
		// iteration order - but a run never unregisters anything: it stays attached to the event
		val ranDuringTheFailedRun = temporaryRuns.get()

		// once the fatal behavior is gone, the event can be retried - and the still-registered
		// temporary runs on it
		r.remove(fatalId)
		assert(r.run())
		assert(temporaryRuns.get() > ranDuringTheFailedRun,
			"the retry must run the temporary again - a fatal must not unregister it")
	}

	test("a behavior failure with no failure handlers is reported") {
		val logger = CapturingLogger()
		Logger.set(logger)
		val r = new BehaviorRegistry("SpecFour")

		r.add { () => throw new RuntimeException("lonely boom") }

		assert(!r.run())
		assertEquals(logger.all.count(m => m.startsWith("ERROR") && m.contains("lonely boom")), 1,
			"the exception must be reported when there is no failure handler to receive it")
		Logger.reset()
	}

	test("a failure id unregistered before the run is reported and removed") {
		val logger = CapturingLogger()
		Logger.set(logger)
		val r = new BehaviorRegistry("SpecFive")
		val goodRuns = new AtomicInteger(0)

		val staleFailId = Behaviors.registerFailCase(_ => (), "spec-br-stale-fail-")
		assert(r.addFailId(staleFailId))
		r.addFail { _ => goodRuns.incrementAndGet() }
		assert(Behaviors.unregister(staleFailId)) // the id goes stale after it was attached

		r.add { () => throw new RuntimeException("boom") }

		assert(!r.run())
		assertEquals(goodRuns.get(), 1, "the remaining handler should still run")
		assertEquals(logger.errorsMentioning(staleFailId), 1, "the stale fail id should be reported exactly once")
		Logger.reset()
	}
}
