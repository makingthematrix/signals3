package io.github.makingthematrix.signals3.actors

import io.github.makingthematrix.signals3.*
import io.github.makingthematrix.signals3.Utils.*
import SystemMsg.*
import actors.Utils.*
import io.github.makingthematrix.signals3.actors.LogActor.LogMsg
import munit.FunSuite

import java.util.concurrent.ConcurrentLinkedQueue
import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*
import ActorId.*
import Threading.defaultContext

/**
 * Regression tests for the message-loss bug class described in LogActor.md, section 9: an append to an
 * actor's `msgs`/`sysMsgs` queue raced the beat's in-place drain of the queue, its O(n) copy threw,
 * and the exception was swallowed by the stream dispatch - the message vanished silently. The intake
 * queues are now `ConcurrentLinkedQueue`s, which cannot lose an append; these tests pin that guarantee
 * by keeping the queues hot (the precondition of the old race: concurrent appends vs. an active drain)
 * and asserting that every message is delivered exactly once.
 *
 * The actors here use a `Reactive(1ms)` heartbeat: every append forces a beat about a millisecond
 * later, so drains run continuously while the flood is still appending - under the old queue this
 * made the loss near-certain instead of a once-in-ten flake. The tests count deliveries on the
 * receiver side, in the receiving behavior - not via the reply of an ask, which would prove nothing
 * about the entries told before it. No `Logger` is used, so the suite cannot interfere with
 * `LogActorSpec`, which shares the JVM-global logger.
 */
class ActorIntakeStressSpec extends FunSuite {

	private given Timeout: FiniteDuration = 15.seconds

	// the number of messages sent through each route per test
	private val N = 3000
	private val K = 500

	// forces a beat on every append, synchronously on the appending thread, so the appends and the
	// drains overlap continuously - under the old queue this makes the loss near-certain instead of
	// a once-in-ten flake
	private val hotBeat: HeartBeatStrategy = HeartBeatStrategy.Reactive(0.milli, 200.millis)

	private def countPrefixed(delivered: ConcurrentLinkedQueue[String], prefix: String): Int =
		delivered.asScala.count(_.startsWith(prefix))

	/** Polls until the expected number of messages is delivered. All the sends have already returned
	  * when this runs, so a count which stops growing means messages were lost: give the queues
	  * 1.5 seconds to make progress and then give up - no fixed timeout, a regression fails fast. */
	private def awaitCount(delivered: ConcurrentLinkedQueue[String], prefixes: String*)(expected: Int): Unit = {
		def total: Int = prefixes.map(countPrefixed(delivered, _)).sum
		var lastCount = 0
		var lastChange = System.currentTimeMillis()
		while (total < expected && System.currentTimeMillis() - lastChange < 1500) {
			Thread.sleep(20)
			val now = total
			if (now != lastCount) {
				lastCount = now
				lastChange = System.currentTimeMillis()
			}
		}
	}

	test("a flood of direct tells into a hot message queue is delivered exactly once") {
		val delivered = new ConcurrentLinkedQueue[String]()
		// a fast behavior: under the old queue, a fast drain shrank the live queue while concurrent
		// append copies were still iterating it, which made their `:+` throw and the append vanish
		val receiver = ActorBuilder[String, Int](0)
			.withId("intake-stress-receiver".act)
			.withHeartbeat(hotBeat)
			.setBehaviorPF { (msg, _) =>
				delivered.add(msg)
				None
			}
			.build()

		for (i <- 1 to N) receiver ! s"intake-flood $i"

		awaitCount(delivered, "intake-flood ")(N)
		assertEquals(delivered.size, N,
			s"only ${delivered.size} of $N direct tells were delivered - ${N - delivered.size} lost in the intake")
		assertEquals(delivered.asScala.toSet.size, N, "some messages were delivered more than once")

		close(receiver)
	}

	test("a flood of wrapped messages routed through the system is delivered exactly once") {
		val delivered = new ConcurrentLinkedQueue[String]()
		val sys = ActorSystem[String]("intake-stress-system".act, hotBeat)

		// a Log-tagged sink: the system routes wrapped log messages to it like to a log actor -
		// through its sysMsgs queue (the wrapped route) - and the direct tells below enter its
		// msgs queue, so both intakes are hot at the same time
		val sink = ActorBuilder[LogMsg, Int](0)
			.withId("intake-stress-sink".act)
			.withHeartbeat(hotBeat)
			.withTags(Set(ActorTag.Log))
			.setBehaviorPF { (msg, _) =>
				msg match {
					case LogMsg.Debug(_,m,_) => delivered.add(m)
					case LogMsg.Info(_,m,_)  => delivered.add(m)
					case other               => delivered.add(other.toString)
				}
				None
			}
			.withSystem(sys)
			.build()

		// the sink must be registered before the flood starts, or the first wrapped messages
		// would find no receiver and be silently ignored (a log-tagged message with no receiver
		// is a deliberate non-error)
		val start = System.currentTimeMillis()
		while (tryResultCF(sys ? AskForRef(tags = Set(ActorTag.Log))).isFailure &&
			System.currentTimeMillis() - start < 5000) Thread.sleep(50)
		assert(tryResultCF(sys ? AskForRef(tags = Set(ActorTag.Log))).isSuccess,
			"the log sink was not registered in the system within 5 seconds")

		// a sender whose behavior floods all three routes in one run: the reply proves that every
		// message was submitted; the delivery is then counted at the sink
		val sender = newActor(sys, "intake-stress-sender".act, { (msg, actor) =>
			if (msg == "go") {
				for (i <- 1 to K) {
					actor.logDebug(s"intake-w $i")      // wrapped: sender -> system's queue -> unwrap -> sink's sysMsgs
					actor.logInfo(s"intake-i $i")       // wrapped, the same route
					sink ! LogMsg.Debug(actor.id, s"intake-p $i") // direct: sink's msgStream -> its msgs queue
				}
			}
			Some("done")
		})

		expectSuccessCF(sender ? "go", "done")

		awaitCount(delivered, "intake-w ", "intake-i ", "intake-p ")(3 * K)
		val w = countPrefixed(delivered, "intake-w ")
		val i = countPrefixed(delivered, "intake-i ")
		val p = countPrefixed(delivered, "intake-p ")
		assertEquals(w, K, s"only $w of $K wrapped debug messages were delivered - ${K - w} lost in the intake")
		assertEquals(i, K, s"only $i of $K wrapped info messages were delivered - ${K - i} lost in the intake")
		assertEquals(p, K, s"only $p of $K direct probe messages were delivered - ${K - p} lost in the intake")
		val wIds = delivered.asScala.filter(_.startsWith("intake-w ")).groupBy(identity).view.mapValues(_.size).toMap
		val iIds = delivered.asScala.filter(_.startsWith("intake-i ")).groupBy(identity).view.mapValues(_.size).toMap
		val pIds = delivered.asScala.filter(_.startsWith("intake-p ")).groupBy(identity).view.mapValues(_.size).toMap
		assertEquals(wIds.count((_, v) => v != 1), 0, "some wrapped debug messages were delivered more than once")
		assertEquals(iIds.count((_, v) => v != 1), 0, "some wrapped info messages were delivered more than once")
		assertEquals(pIds.count((_, v) => v != 1), 0, "some direct probe messages were delivered more than once")

		close(sender, sink, sys)
	}
}
