package io.github.makingthematrix.signals3.actors

import io.github.makingthematrix.signals3.*
import io.github.makingthematrix.signals3.Behaviors.*
import io.github.makingthematrix.signals3.PBehId.*
import io.github.makingthematrix.signals3.Utils.*
import io.github.makingthematrix.signals3.actors.ActorId.*
import io.github.makingthematrix.signals3.actors.SystemMsg.*
import io.github.makingthematrix.signals3.actors.Utils.*
import munit.FunSuite

import scala.concurrent.duration.*
import scala.reflect.ClassTag

/**
 * Tests for communication between actors using different message types, based on the `into[Msg]`
 * parameters of `ask` and `tell` in `Actor`, `OtherActor`, `ActorRef`, `ActorSystem`, and `RemoteSystem`.
 *
 * The suite covers:
 * - a conversion inserted at the call site of every overload of `tell`/`ask`/`!`/`?`,
 * - the semantics of those conversions (applied once, skipped for already-conforming arguments, failing at the sender),
 * - cross-type communication between two actor systems through [[ConversionRemoteSystem]].
 *
 * NOTE: This file deliberately does NOT import `scala.language.implicitConversions`.
 * All conversions below are inserted because the parameters they are passed to are `into` types.
 * The suite compiling at all is part of the regression test for that mechanism.
 */
class ConversionActorSpec extends FunSuite {

  // ============================================================================================
  // Fixtures
  // ============================================================================================

  sealed trait Proto
  object Proto {
    final case class Num(n: Int) extends Proto
    final case class Text(s: String) extends Proto
  }
  import Proto.*

	given Serializer[Proto] = new Serializer[Proto]{
		override def serialize(t: Proto): String = t match {
			case Num(n) => s"num:$n"
			case Text(s) => s"text:$s"
		}

		override def deserialize(s: String): Option[Proto] = {
			val arr = s.split(':')
			arr(0) match {
				case "num" => arr(1).toIntOption.map(Num(_))
				case "text" => Option(Text(arr(1)))
				case _ => None
			}
		}
	}

	
	// A marker type: the conversion appends '#', so the behavior can detect how many times it ran.
  final case class Tag(s: String)
  // A type whose conversion always fails.
  final case class Poison()

  // Message types of two actor systems connected through ConversionRemoteSystem.
  // MsgA -> MsgB doubles, MsgB -> MsgA halves, so a double application of either
  // conversion changes the result of the round trip.
  final case class MsgA(x: Int)
	given Serializer[MsgA] = new Serializer[MsgA]{
		override def serialize(t: MsgA): String = t.x.toString
		override def deserialize(s: String): Option[MsgA] = s.toIntOption.map(MsgA(_))
	}
  final case class MsgB(y: Int)
	given Serializer[MsgB] = new Serializer[MsgB] {
		override def serialize(t: MsgB): String = t.y.toString
		override def deserialize(s: String): Option[MsgB] = s.toIntOption.map(MsgB(_))
	}

  given Conversion[Int, Proto]    = n => Num(n)
  given Conversion[String, Proto] = s => Text(s)
  given Conversion[Tag, Proto]    = t => Text(t.s + "#")
  given Conversion[Poison, Proto] = _ => throw new IllegalArgumentException("poison conversion")
  given Conversion[MsgA, MsgB]    = m => MsgB(m.x * 2)
  given Conversion[MsgB, MsgA]    = m => MsgA(m.y / 2)

  // ============================================================================================
  // Helpers
  // ============================================================================================

  private val eventContext = EventContext()
  import Threading.defaultContext

  given Timeout: FiniteDuration = 5.seconds

	override def beforeEach(context: BeforeEach): Unit = {
		eventContext.start()
		Behaviors.reset()
	}

	override def afterEach(context: AfterEach): Unit = {
		eventContext.stop()
		Behaviors.reset()
	}

  private def newActor[Msg: {ClassTag, Serializer}](sys: ActorSystem[Msg], id: ActorId, behaviors: (PBehId, PF[Msg, Int])*): Actor[Msg, Int] & Closeable = {
    behaviors.foreach(pbeh => assert(Behaviors.registerPBeh(pbeh)))
	  ActorBuilder[Msg, Int](0).withId(id).withSystem(sys).setBehavior(behaviors.map(_._1).last).build()
  }

	private def newActorWithBehavior[Msg : {ClassTag, Serializer}](sys: ActorSystem[Msg], id: ActorId, behaviorId: PBehId): Actor[Msg, Int] & Closeable = {
		ActorBuilder[Msg, Int](0).withId(id).withSystem(sys).setBehavior(behaviorId).build()
	}

  // Independent sends can arrive in either order. Check the converted values and their multiplicities.
  private def assertDelivered[M](got: Signal[Seq[M]], expected: M*)(using munit.Location): Unit = {
    def counts(messages: Seq[M]): Map[M, Int] = messages.groupMapReduce(identity)(_ => 1)(_ + _)
    assert(waitFor(got.map(counts), counts(expected)), s"expected $expected (in any order), got ${got.currentValue}")
  }

  /** Two actor systems with different message types: B is registered on A through a conversion bridge. */
  private def convertedBridge(): (ActorSystem[MsgA], ActorSystem[MsgB]) = {
    val a = newSystem[MsgA]("A".act)
    val b = newSystem[MsgB]("B".act)
    awaitCF(a ? RegisterSystem(ConversionRemoteSystem[MsgA, MsgB](b.toRemote)))
    (a, b)
  }

  // ============================================================================================
  // A. Conversions through every entry point of a single actor
  // ============================================================================================

  test("bang and tell convert the argument and deliver the converted message to the behavior") {
    val got = Signal(Seq.empty[Proto])
    val actor = create[Proto] { case (p, _) => got.mutate(_ :+ p); None }
    actor ! 42
    actor.tell("hello")
    assertDelivered(got, Num(42), Text("hello"))
    close(actor)
  }

  test("ask converts the argument and returns the response typed as Msg") {
    val actor = create[Proto] {
      case (Num(n), _)  => Some(Text(s"N:$n"))
      case (Text(s), _) => Some(Text(s"T:$s"))
    }
    expectSuccessCF(actor ? 42, Text("N:42"))
    expectSuccessCF(actor.ask("hi"), Text("T:hi"))
    close(actor)
  }
	
  test("path-based tell and ask convert the argument") {
    val got = Signal(Seq.empty[Proto])
    val actor = create[Proto] {
      case (p @ Num(n), _)  => got.mutate(_ :+ p); Some(Text(s"N:$n"))
      case (p @ Text(s), _) => got.mutate(_ :+ p); Some(Text(s"T:$s"))
    }
    expectSuccessCF(actor.ask(42, ActorPath.Direct), Text("N:42"))
    expectSuccessCF(actor.ask("hi", ActorPath.Direct), Text("T:hi"))

    actor.tell(7, ActorPath.Direct)
    actor.tell("eight", ActorPath.Direct)

    assertDelivered(got, Num(42), Text("hi"), Num(7), Text("eight"))
    close(actor)
  }

  test("OtherActor extensions convert arguments sent from inside a behavior") {
    val got = Signal(Seq.empty[Proto])
    val asked = Signal[Proto](Text(""))
    val bid: PF[Proto, Unit] = {
      case (p @ Num(n), _) => got.mutate(_ :+ p); Some(Text(s"R:$n"))
      case (p, _)         => got.mutate(_ :+ p); None
    }
    val receiver = createWithBehaviors("bid".pbeh -> bid)
    val sender = create[Proto] { case _ =>
      receiver ! 42
      (receiver ? 7).pipeTo(asked)
      receiver.tell("hello")
      receiver.tell("tagged")
      None
    }
    sender ! Num(0)
    assertDelivered(got, Num(42), Num(7), Text("hello"), Text("tagged"))
    assert(waitFor(asked, Text("R:7")), asked.currentValue.toString)
    close(sender, receiver)
  }

  test("LocalActorRef converts arguments through its tell and ask overloads") {
    val sys = newSystem[Proto]("sysLocalRef".act)
    val got = Signal(Seq.empty[Proto])
    val echo: PF[Proto, Int] = { case (p, _) => got.mutate(_ :+ p); Some(Text(s"ok:$p")) }
    val target = newActor(sys, "target".act, "default".pbeh -> echo)
    val ref = awaitRef(sys, "target".act)
    assert(ref.isLocal)

    ref ! 42
    ref.tell("hello")
    ref ! Text("hello2")
    assertDelivered(got, Num(42), Text("hello"), Text("hello2"))

    expectSuccessCF(ref ? 7, Text("ok:Num(7)"))
    expectSuccessCF(ref.ask("asked"), Text("ok:Text(asked)"))
    expectSuccessCF(ref ? Text("asked2"), Text("ok:Text(asked2)"))
    close(target, sys)
  }

  test("RemoteActorRef converts arguments through its tell and ask overloads") {
    val a = newSystem[Proto]("remoteA".act)
    val b = newSystem[Proto]("remoteB".act)
    awaitCF(a ? RegisterSystem(b.toRemote))
    val got = Signal(Seq.empty[Proto])
    val echo: PF[Proto, Int] = { case (p, _) => got.mutate(_ :+ p); Some(Text(s"ok:$p")) }
    val onB = newActor(b, "onB".act, "default".pbeh -> echo)
    awaitRef(b, "onB".act)

    resultCF(a ? AskForRef("onB".act, "remoteB".act)) match {
      case Ref(ref0) =>
        val ref = ref0.asInstanceOf[ActorRef[Proto]]
        assert(!ref.isLocal)
        assertEquals(ref.path, ActorPath.Remote("remoteB".act, "onB".act))

        ref ! 42
        ref ! "hello"
        assertDelivered(got, Num(42), Text("hello"))
        expectSuccessCF(ref ? 7, Text("ok:Num(7)"))
        expectSuccessCF(ref.ask("asked"), Text("ok:Text(asked)"))
        expectSuccessCF(ref ? Text("asked2"), Text("ok:Text(asked2)"))
      case other => fail(s"Unexpected AskForRef response: $other")
    }
    close(onB, a, b)
  }

  // ============================================================================================
  // B. Conversion semantics
  // ============================================================================================

  test("an argument that already conforms to Msg is delivered without any conversion") {
    // even with a Conversion[Proto, Proto] in scope, exact and subtype arguments are passed as-is;
    // summoning the given to keep the compiler from reporting it as unused - the point is that
    // it is never selected for arguments that already conform
    given Conversion[Proto, Proto] = p => Text(s"converted:${p.toString}")
    locally(summon[Conversion[Proto, Proto]])
    val actor = create[Proto] { case (p, _) => Some(Text(s"got:$p")) }
    expectSuccessCF(actor ? Num(1), Text("got:Num(1)"))
    expectSuccessCF(actor ? Text("x"), Text("got:Text(x)"))
    // convertible types still convert in the same scope
    expectSuccessCF(actor ? 5, Text("got:Num(5)"))
    close(actor)
  }

  test("the conversion is applied exactly once across direct, LocalActorRef, and RemoteActorRef chains") {
    // the Tag conversion appends one '#'; a message passing through a chain of nested `into` parameters
    // (ref -> system -> actor) must still contain exactly one
    val direct = create[Proto] { case (Text(s), _) => Some(Text(s)) }
    expectSuccessCF(direct ? Tag("direct"), Text("direct#"))
    close(direct)

    val sys = newSystem[Proto]("tagLocal".act)
    val pbehId = Behaviors.registerPF[Proto, Int] { case (Text(s), _) => Some(Text(s)) }
    val target = newActorWithBehavior(sys, "t".act, pbehId)
    val ref = awaitRef(sys, "t".act)
    expectSuccessCF(ref ? Tag("local"), Text("local#"))
    close(target, sys)

    val a = newSystem[Proto]("tagRemoteA".act)
    val b = newSystem[Proto]("tagRemoteB".act)
    awaitCF(a ? RegisterSystem(b.toRemote))
    val onB = newActorWithBehavior(b, "onB".act, pbehId)
    awaitRef(b, "onB".act)
    resultCF(a ? AskForRef("onB".act, "tagRemoteB".act)) match {
      case Ref(ref0) =>
        expectSuccessCF(ref0.asInstanceOf[ActorRef[Proto]] ? Tag("remote"), Text("remote#"))
      case other => fail(s"Unexpected AskForRef response: $other")
    }
    close(onB, a, b)
  }

  test("the right conversion is selected for each source type") {
    val got = Signal(Seq.empty[Proto])
    val actor = create[Proto] { case (p, _) => got.mutate(_ :+ p); None }
    actor ! 42
    actor ! "text"
    assertDelivered(got, Num(42), Text("text"))
    close(actor)
  }

  test("a failing conversion throws at the sender and delivers nothing, leaving the actor usable") {
    val got = Signal(Seq.empty[Proto])
    val actor = create[Proto] { case (p, _) => got.mutate(_ :+ p); None }
    // the conversion is inserted at the call site, before the message enters the actor machinery
    intercept[IllegalArgumentException] { actor ! Poison(); () }
    intercept[IllegalArgumentException] { actor ? Poison(); () }
    awaitAllTasks
    assert(got.currentValue.exists(_.isEmpty), s"nothing should be delivered, got ${got.currentValue}")
    // the actor itself was not affected
    actor ! 42
    assertDelivered(got, Num(42))
    close(actor)
  }

  // ============================================================================================
  // C. Two actors in one system
  // ============================================================================================

  test("a behavior can send a converted message to another actor through a Local path") {
    val sys = newSystem[Proto]("sysC1".act)
    val got = Signal(Seq.empty[Proto])
    val target = newActor(sys, "target".act, "default1".pbeh -> { case (p, _) => got.mutate(_ :+ p); None })
    awaitRef(sys, "target".act)
    val sender = newActor(sys, "sender".act, "default2".pbeh -> { case (_, a) => a.tell(42, ActorPath.Local("target".act)); None })
    sender ! Num(0)
    assertDelivered(got, Num(42))
    close(sender, target, sys)
  }

  test("a behavior can ask another actor through a Local path with a converted message") {
    val sys = newSystem[Proto]("sysC2".act)
    val target = newActor(sys, "target".act, "default1".pbeh -> { case (p, _) => Some(Text(s"ack:$p")) })
    awaitRef(sys, "target".act)
    val rsp = Signal[Proto](Text(""))
    val sender = newActor(sys, "sender".act, "default2".pbeh -> { case (_, a) =>
      a.ask("ping", ActorPath.Local("target".act)).pipeTo(rsp); None
    })
    sender ! Num(0)
    assert(waitFor(rsp, Text("ack:Text(ping)")), rsp.currentValue.toString)
    close(sender, target, sys)
  }

  // ============================================================================================
  // D. Cross-system communication through ConversionRemoteSystem
  // ============================================================================================

  test("tell across a ConversionRemoteSystem bridge converts to the target system's message type") {
    val (a, b) = convertedBridge()
    val got = Signal(Seq.empty[MsgB])
    val onB = newActor(b, "onB".act, "default".pbeh -> { case (m, _) => got.mutate(_ :+ m); None })
    awaitRef(b, "onB".act)
    // MsgA(21) becomes MsgB(42) on B
    a.tell(MsgA(21), ActorPath.Remote("B".act, "onB".act))
    assertDelivered(got, MsgB(42))
    close(onB, a, b)
  }

  test("ask across the bridge converts the message and converts the response back") {
    val (a, b) = convertedBridge()
    val onB = newActor(b, "onB".act, "default".pbeh -> { case (MsgB(y), _) => Some(MsgB(y + 1)) })
    awaitRef(b, "onB".act)
    // MsgA(21) -> MsgB(42) -> response MsgB(43) -> MsgA(21); a second back-conversion would give MsgA(10)
    expectSuccessCF(a.ask(MsgA(21), ActorPath.Remote("B".act, "onB".act)), MsgA(21))
    close(onB, a, b)
  }
	
  test("a ref from cross-system AskForRef over the bridge routes back through the sender system and converts") {
    val (a, b) = convertedBridge()
    val got = Signal(Seq.empty[MsgB])
    val onB = newActor(b, "onB".act, "default".pbeh -> { case (m, _) => got.mutate(_ :+ m); Some(MsgB(m.y + 1)) })
    awaitRef(b, "onB".act)
    resultCF(a ? AskForRef("onB".act, "B".act)) match {
      case Ref(ref0) =>
        val ref = ref0.asInstanceOf[ActorRef[MsgA]]
        assert(!ref.isLocal)
        assertEquals(ref.path, ActorPath.Remote("B".act, "onB".act))
        // the ref is bound to A, so every send re-routes through A's registry and converts
        ref ! MsgA(7) // MsgA(7) -> MsgB(14)
        expectSuccessCF(ref ? MsgA(7), MsgA(7)) // MsgB(14) -> MsgB(15) -> MsgA(7)
        assertDelivered(got, MsgB(14), MsgB(14))
      case other => fail(s"Unexpected AskForRef response: $other")
    }
    close(onB, a, b)
  }

  test("mirrored registrations convert in the opposite direction on the peer") {
    val a = newSystem[MsgA]("A".act)
    val b = newSystem[MsgB]("B".act)
    awaitCF(a ? RegisterSystem(ConversionRemoteSystem[MsgA, MsgB](b.toRemote)))
    awaitCF(b ? RegisterSystem(ConversionRemoteSystem[MsgB, MsgA](a.toRemote)))
    val got = Signal(Seq.empty[MsgA])
    val onA = newActor(a, "onA".act, "default".pbeh -> { case (m, _) => got.mutate(_ :+ m); Some(MsgA(m.x + 1)) })
    awaitRef(a, "onA".act)
    // MsgB(50) -> MsgA(25) -> response MsgA(26) -> MsgB(52)
    expectSuccessCF(b.ask(MsgB(50), ActorPath.Remote("A".act, "onA".act)), MsgB(52))
    assertDelivered(got, MsgA(25))
    close(onA, a, b)
  }

  test("system messages pass through the bridge unchanged") {
    val (a, b) = convertedBridge()
    val convB = ConversionRemoteSystem[MsgA, MsgB](b.toRemote)
    awaitCF(convB.ask(SystemMsg.Pause))
    assert(waitFor(b.isPausedSignal, true))
    convB.tell(SystemMsg.Unpause)
    assert(waitFor(b.isPausedSignal, false))
    close(a, b)
  }

  test("a ref from cross-system AskForRefAsync over the bridge routes back through the sender system and converts") {
    val (a, b) = convertedBridge()
    val got = Signal(Seq.empty[MsgB])
    val onB = newActor(b, "onB2".act, "default".pbeh -> { case (m, _) => got.mutate(_ :+ m); None })
    awaitRef(b, "onB2".act)
    val capturer = CapturingBaseActor(a)
    capturer.initialize()

    expectSuccessCF(a ? AskForRefAsync(capturer, "onB2".act, "B".act), Done)
    val ref = awaitCaptured(capturer)
    // like the ref from the sync AskForRef, the delivered ref is bound to A:
    // every send re-routes through A's registry and converts
    assert(!ref.isLocal, "the sender received a local ref to an actor behind a conversion bridge")
    assertEquals(ref.path, ActorPath.Remote("B".act, "onB2".act))
    ref ! MsgA(7) // MsgA(7) -> MsgB(14)
    assertDelivered(got, MsgB(14))
    close(onB, a, b)
  }
}
