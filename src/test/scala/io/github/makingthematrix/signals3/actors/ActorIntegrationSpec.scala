package io.github.makingthematrix.signals3.actors

import io.github.makingthematrix.signals3.*
import io.github.makingthematrix.signals3.Behaviors.*
import io.github.makingthematrix.signals3.PBehId.*
import io.github.makingthematrix.signals3.Utils.*
import io.github.makingthematrix.signals3.actors.Actor.InvalidIdException
import io.github.makingthematrix.signals3.actors.ActorId.*
import io.github.makingthematrix.signals3.actors.SystemMsg.*
import io.github.makingthematrix.signals3.actors.Utils.*
import munit.FunSuite

import scala.concurrent.duration.*
import scala.concurrent.{Await, Future}
import scala.util.{Failure, Success}

/**
 * Integration tests for Actor focusing on thread safety and concurrent behavior modifications.
 * These tests verify that behavior modifications through system messages are thread-safe.
 */
class ActorIntegrationSpec extends FunSuite {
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

  // ============================================================================
  // Spawn: Core ? Round-Trip
  // ============================================================================

  test("Spawn via ? returns NewChild with a working child") {
    val parent = create[String] { case (msg, _) => Some(s"Parent: $msg") }
    val child = spawn(parent)(Spawn())
    expectSuccessCF(child ? "42", "Parent: 42") // inherited behavior
    close(child)
    close(parent)
  }

  // ============================================================================
  // Spawn: Explicit Parameters Override Inheritance
  // ============================================================================

  test("Spawn with explicit id sets child.id") {
    val parent = create[String] { case (msg, _) => Some(s"P: $msg") }
    val child = spawn(parent)(Spawn(actorId = "my-child".act))
    assertEquals(child.id.str, "my-child")
    close(child)
    close(parent)
  }

  test("Spawn with an explicit behavior overrides inheritance") {
    val parent = create[String] { case (msg, _) => Some(s"Parent: $msg") }
    val childBeh: PF[String, Unit] = { case (msg, _) => Some(s"Child: $msg") }
	  Behaviors.registerPBeh("c".pbeh -> childBeh)
    val child = spawn(parent)(Spawn(behavior = "c".pbeh))
    expectSuccessCF(child ? "1", "Child: 1")
    expectSuccessCF(parent ? "1", "Parent: 1")
    close(child)
    close(parent)
  }

  // ============================================================================
  // Spawn: onInit and Dispatch Modes
  // ============================================================================

  test("Spawn with onInit runs it on the child during initialization") {
    val parent = create[String] { case (msg, _) => Some(s"P: $msg") }
    val flag = Signal(false)
    var receivedChild: Option[MutableActor[String, Unit]] = None
	  val tbehId: TBehId = Behaviors.registerTF[String, Unit] { c =>
		  receivedChild = Some(c)
		  flag ! true
	  }
    val child = spawn(parent)(Spawn(onInit = Set[BehId | TBehId](tbehId)))
    waitFor(flag, true)
    assert(receivedChild.exists(rc => rc.id == child.id), "onInit should receive the child actor")
    close(child)
    close(parent)
  }

  // ============================================================================
  // Spawn: Parent-Child Graph
  // ============================================================================

  test("Multiple children have distinct ids and all work") {
    val parent = create[String] { case (msg, _) => Some(s"P: $msg") }
    val c1 = spawn(parent)(Spawn())
    val c2 = spawn(parent)(Spawn())
    val c3 = spawn(parent)(Spawn())
    assert(c1.id != c2.id)
    assert(c2.id != c3.id)
    assert(c1.id != c3.id)
    expectSuccessCF(c1 ? "1", "P: 1")
    expectSuccessCF(c2 ? "2", "P: 2")
    expectSuccessCF(c3 ? "3", "P: 3")
    close(c1)
    close(c2)
    close(c3)
    close(parent)
  }

  test("Child can spawn a grandchild (hierarchical spawning)") {
    val parent = create[String] { case (msg, _) => Some(s"P: $msg") }
    val child = spawn(parent)(Spawn())
    val grandchild = spawn(child)(Spawn())
    expectSuccessCF(grandchild ? "1", "P: 1")
    close(grandchild)
    close(child)
    close(parent)
  }

  test("Spawn with a duplicate explicit id is rejected with InvalidId") {
    val parent = create[String] { case (msg, _) => Some(s"P: $msg") }
    val first = spawn(parent)(Spawn(actorId = "dup".act))
    expectSuccessCF(first ? "1", "P: 1")
    expectFailureCF(parent ? Spawn(actorId = "dup".act), InvalidIdException("dup".act))
    close(first)
    close(parent)
  }

  test("A freed id can be re-spawned after the child closes") {
    val parent = create[String] { case (msg, _) => Some(s"P: $msg") }
    val c1 = spawn(parent)(Spawn(actorId = "x".act))
    close(c1)
    // After close, the child sends ActorClosed to parent, which removes it; re-spawn should succeed
    val c2 = spawn(parent)(Spawn(actorId = "x".act))
    assertEquals(c2.id.str, "x")
    expectSuccessCF(c2 ? "1", "P: 1")
    close(c2)
    close(parent)
  }

  // ============================================================================
  // Spawn: Lifecycle Interaction
  // ============================================================================

  test("Spawn works on a paused actor (system messages bypass pause)") {
    val parent = create[String] { case (msg, _) => Some(s"P: $msg") }
    parent ! SystemMsg.Pause
    waitFor(parent.isPausedSignal, true)
    val child = spawn(parent)(Spawn())
    expectSuccessCF(child ? "1", "P: 1")
    close(child)
    close(parent)
  }

  test("Spawn on a closed actor fails with ActorIsClosed") {
    val parent = create[String] { case (msg, _) => Some(s"P: $msg") }
    close(parent)
    expectFailureCF(parent ? Spawn(), Actor.actorIsClosed)
  }

  test("Closing the parent cascades close to all children") {
    val inited = Signal(0)
    val parent = create[String] { case (msg, _) => Some(s"P: $msg") }
    var c1: Actor[String, Unit] & CanBeClosed = null
    spawn(parent)(Spawn(onInit = Set[TBehId | BehId](Behaviors.registerTF[String, Unit] { c => c1 = c; inited.mutate(n => n + 1) })))
    var c2: Actor[String, Unit] & CanBeClosed = null
    spawn(parent)(Spawn(onInit = Set[TBehId | BehId](Behaviors.registerTF[String, Unit] { c => c2 = c; inited.mutate(n => n + 1) })))

    waitFor(inited, 2)

    close(parent) // close waits for parent.isClosedSignal; cascade is bang-based
    waitFor(c1.isClosedSignal, true)
    waitFor(c2.isClosedSignal, true)
  }

  test("Closing the parent cascades close to grandchildren") {
    val inited = Signal(0)
    val parent = create[String] { case (msg, _) => Some(s"P: $msg") }
    var child: Actor[String, Unit] & CanBeClosed = null
    spawn(parent)(Spawn(onInit = Set[TBehId | BehId](Behaviors.registerTF[String, Unit] { c => child = c; inited.mutate(n => n + 1) })))
    var grandchild: Actor[String, Unit] & CanBeClosed = null
    spawn(child)(Spawn(onInit = Set[TBehId | BehId](Behaviors.registerTF[String, Unit] { c => grandchild = c; inited.mutate(n => n + 1) })))

    waitFor(inited, 2)

    close(parent)
    waitFor(child.isClosedSignal, true)
    waitFor(grandchild.isClosedSignal, true)
  }

  test("An independently closed child does not close its siblings or the parent") {
    val inited = Signal(0)

    val parent = create[String] { case (msg, _) => Some(s"P: $msg") }
    var c1: Actor[String, Unit] & CanBeClosed = null
    spawn(parent)(Spawn(onInit = Set[TBehId | BehId](Behaviors.registerTF[String, Unit] { c => c1 = c; inited.mutate(n => n + 1) })))
    var c2: Actor[String, Unit] & CanBeClosed = null
    spawn(parent)(Spawn(onInit = Set[TBehId | BehId](Behaviors.registerTF[String, Unit] { c => c2 = c; inited.mutate(n => n + 1) })))

    waitFor(inited, 2)

    awaitCF(c1 ? Close)

    waitFor(c1.isClosedSignal, true)
    assert(!c2.isClosed, "Sibling should not be closed")

    assert(!parent.isClosed, "Parent should not be closed")
    expectSuccessCF(parent ? "1", "P: 1")
    expectSuccessCF(c2 ? "2", "P: 2")

    close(parent)
  }

  // ============================================================================
  // Spawn: Concurrency and Thread-Safety
  // ============================================================================

  test("Concurrent spawning from multiple threads is thread-safe") {
    val parent = create[String] { case (msg, _) => Some(s"P: $msg") }

    val numThreads = 10
    val spawnsPerThread = 5
    val expected = numThreads * spawnsPerThread
    val children = scala.collection.concurrent.TrieMap.empty[ActorId, ActorRef[String]]

    val futures: Seq[Future[Unit]] = (0 until numThreads).map { _ =>
      Future {
        (0 until spawnsPerThread).foreach { _ =>
          resultCF(parent ? Spawn()) match {
            case SystemMsg.Ref(c) => children.put(c.id, c.asInstanceOf[ActorRef[String]])
            case other                 => throw new AssertionError(s"Unexpected response: $other")
          }
        }
      }
    }
    Await.result(Future.sequence(futures), 20.seconds)

    assertEquals(children.size, expected)
    // All ids distinct
    assertEquals(children.keySet.size, expected)
    // Every child initialized and working
    children.values.foreach { c =>
      assertEquals(resultCF(c ? "1"), "P: 1")
    }
    // Close all children then parent
    children.values.foreach(close)
    close(parent)
  }

  test("Spawning does not interfere with concurrent message processing") {
    val parent = create[String] { case (msg, _) => Some(s"P: $msg") }
    val messageFutures: Seq[Future[String]] = (0 until 100).map { i =>
      Future { resultCF(parent ? i.toString) }
    }
    val spawnFutures: Seq[Future[Unit]] = (0 until 50).map { _ =>
      Future {
        resultCF(parent ? Spawn()) match {
          case SystemMsg.Ref(_) => ()
          case other            => throw new AssertionError(s"Unexpected: $other")
        }
      }
    }

    val msgResults = Await.result(Future.sequence(messageFutures), 20.seconds)
    Await.result(Future.sequence(spawnFutures), 20.seconds)
    assertEquals(msgResults.size, 100)
    assert(msgResults.forall(_.nonEmpty))
    close(parent)
  }

  test("Parent and child process messages concurrently without interference") {
    val parent = create[Int, Int](0, { case (msg, a) => a.state += msg; Some(a.state) })
    val child = spawn(parent)(Spawn())

    val parentCount = SourceSignal(0)
    val childCount = SourceSignal(0)

    val parentFutures: Seq[Future[Unit]] = (0 until 50).map { i =>
      Future {
        awaitCF(parent ? i)
        parentCount.mutate(_ + 1)
      }
    }
    val childFutures: Seq[Future[Unit]] = (0 until 50).map { i =>
      Future {
        awaitCF(child ? i)
        childCount.mutate(_ + 1)
      }
    }

    Await.result(Future.sequence(parentFutures), 20.seconds)
    Await.result(Future.sequence(childFutures), 20.seconds)
    waitFor(parentCount, 50)
    waitFor(childCount, 50)

    close(child)
    close(parent)
  }

  test("Concurrent spawns with the same explicit id yield exactly one child") {
    val parent = create[String] { case (msg, _) => Some(s"P: $msg") }
    val numThreads = 10
    val newChildCount = SourceSignal(0)
    val invalidIdCount = SourceSignal(0)
    val childRef = new java.util.concurrent.atomic.AtomicReference[Option[ActorRef[String]]](None)

    val futures: Seq[Future[Unit]] = (0 until numThreads).map { _ =>
      Future {
        tryResultCF(parent ? Spawn(actorId = "race".act)) match {
          case Success(SystemMsg.Ref(c)) =>
            childRef.compareAndSet(None, Some(c.asInstanceOf[ActorRef[String]]))
            newChildCount.mutate(_ + 1)
          case Failure(InvalidIdException(_)) =>
            invalidIdCount.mutate(_ + 1)
          case other =>
            fail(s"Unexpected response: $other")
        }
      }
    }
    Await.result(Future.sequence(futures), 20.seconds)

    waitFor(newChildCount, 1)
    waitFor(invalidIdCount, numThreads - 1)

    val child = childRef.get.getOrElse(fail("No child was created"))
    expectSuccessCF(child ? "1", "P: 1")
    close(child)
    close(parent)
  }

  // ============================================================================
  // Spawn: Bang (!) Path
  // ============================================================================

  test("Spawn via ! creates a child without returning a reference") {
    val parent = create[String] { case (msg, _) => Some(s"P: $msg") }
    val flag = Signal(false)
    var ref: Option[MutableActor[String, Unit]] = None
    parent ! Spawn(onInit = Set[TBehId | BehId](Behaviors.registerTF[String, Unit] { c =>
      ref = Some(c)
      flag ! true
    }))
    waitFor(flag, true)
    val child = ref.getOrElse(fail("onInit did not capture the child reference"))
    expectSuccessCF(child ? "42", "P: 42")
    expectSuccessCF(child ? Close, Done)
    close(parent)
  }
}
