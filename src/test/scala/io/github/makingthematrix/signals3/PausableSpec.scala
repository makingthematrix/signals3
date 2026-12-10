package io.github.makingthematrix.signals3

import io.github.makingthematrix.signals3.Utils.*
import BehId.*
import FailId.*

class PausableSpec extends munit.FunSuite {
  import EventContext.Implicits.global
  import Threading.defaultContext

  // ===== Pausable Trait Tests =====

  test("Pausable trait - the isPaused state machine") {
    val pausable = new Pausable {}
    assert(!pausable.isPaused)
    pausable.pause()
    assert(pausable.isPaused)
    pausable.unpause()
    assert(!pausable.isPaused)
  }

  test("Pausable trait - multiple pause calls keep it paused") {
    val pausable = new Pausable {}
    pausable.pause()
    pausable.pause()
    pausable.pause()
    assert(pausable.isPaused)
  }

  test("Pausable trait - onPause callback is triggered when paused") {
    val pausable = new Pausable {}
    var callbackCalled = false
    pausable.onPause { () =>  callbackCalled = true  }
    
    assert(!callbackCalled)
    pausable.pause()
    assert(callbackCalled)
  }

  test("Pausable trait - onPause callback is not triggered by unpause") {
    val pausable = new Pausable {}
    var callbackCalled = false
    pausable.onPause { () =>  callbackCalled = true  }
    
    pausable.pause()
    assert(callbackCalled)
    callbackCalled = false
    pausable.unpause()
    assert(!callbackCalled)
  }

  test("Pausable trait - onPause callback is triggered on each separate pause") {
    val pausable = new Pausable {}
    var callbackCount = 0
    pausable.onPause { () =>  callbackCount += 1  }
    
    pausable.pause()
    assertEquals(callbackCount, 1)
    pausable.unpause()
    pausable.pause()
    assertEquals(callbackCount, 2)
    pausable.unpause()
    pausable.pause()
    assertEquals(callbackCount, 3)
  }

  // ===== Stream Pausability Tests =====

  test("Stream - events are not dispatched when paused") {
    val src = CloseableSourceStream[Int]()
    val received = Signal(Seq.empty[Int])
    
    src.foreach { n => received.mutate(_ :+ n) }
    
    src ! 1
    waitForResult(received, Seq(1))
    
    src.pause()
    assert(src.isPaused)
    
    src ! 2
    src ! 3
    awaitAllTasks
    
    // Events 2 and 3 should not have been received
    assert(waitForResult(received, Seq(1)))
    
    src.unpause()
    assert(!src.isPaused)
    
    // After unpausing, new events should come through
    src ! 4
    waitForResult(received, Seq(1, 4))
  }

  test("Stream - events sent while paused are lost and not dispatched after unpause") {
    // This is actually NOT the case - events sent while paused are LOST
    // The pause only affects future dispatch calls, not buffering
    val src = CloseableSourceStream[Int]()
    val received = Signal(Seq.empty[Int])
    
    src.foreach { n => received.mutate(_ :+ n) }
    
    src ! 1
    waitForResult(received, Seq(1))
    
    src.pause()
    src ! 2  // This event is lost because dispatch checks isPaused
    src ! 3  // This event is also lost
    
    awaitAllTasks
    assert(waitForResult(received, Seq(1)))
    
    src.unpause()
    src ! 4
    waitForResult(received, Seq(1, 4))
    
    // Events 2 and 3 are lost - they were sent while paused
    assert(!waitForResult(received, Seq(1, 2, 3, 4)))
  }

  test("Stream - onPause callback is triggered") {
    val src = CloseableSourceStream[Int]()
    val pausedSignal = Signal(false)
    
    src.onPause { () =>  pausedSignal ! true  }
    
    assert(!pausedSignal.currentValue.contains(true))
    src.pause()
    waitForResult(pausedSignal, true)
  }

  test("Stream - can pause and unpause multiple times") {
    val src = CloseableSourceStream[Int]()
    val received = Signal(Seq.empty[Int])
    
    src.foreach { n => received.mutate(_ :+ n) }
    
    // First batch
    src ! 1
    waitForResult(received, Seq(1))
    
    // First pause
    src.pause()
    src ! 2
    awaitAllTasks
    assert(waitForResult(received, Seq(1)))
    
    // First unpause
    src.unpause()
    src ! 3
    waitForResult(received, Seq(1, 3))
    
    // Second pause
    src.pause()
    src ! 4
    awaitAllTasks
    assert(waitForResult(received, Seq(1, 3)))
    
    // Second unpause
    src.unpause()
    src ! 5
    waitForResult(received, Seq(1, 3, 5))
  }

  test("Stream - pausing a SourceStream prevents publishing") {
    val src = CloseableSourceStream[Int]()
    val received = Signal(Seq.empty[Int])
    
    src.foreach { n => received.mutate(_ :+ n) }
    
    src ! 1
    waitForResult(received, Seq(1))
    
    src ! 2
    waitForResult(received, Seq(1, 2))
    
    src.pause()
    assert(src.isPaused)
    
    src ! 3
    src ! 4
    awaitAllTasks
    
    // Events 3 and 4 should not have been received because stream was paused
    assert(waitForResult(received, Seq(1, 2)))
    
    src.unpause()
    src ! 5
    waitForResult(received, Seq(1, 2, 5))
  }

  // ===== Signal Pausability Tests =====

  test("Signal - value changes are not published when paused") {
    val sig = CloseableSourceSignal(0)
    val received = Signal(Seq.empty[Int])
    
    sig.foreach { n => received.mutate(_ :+ n) }
    
    // Initial value 0 is sent to subscriber immediately
    waitForResult(received, Seq(0))
    
    sig ! 1
    waitForResult(received, Seq(0, 1))
    
    sig.pause()
    assert(sig.isPaused)
    
    sig ! 2
    sig ! 3
    awaitAllTasks
    
    // Value changes while paused should not be published
    assert(waitForResult(received, Seq(0, 1)))
    
    sig.unpause()
    assert(!sig.isPaused)
    
    // After unpausing, new changes should be published
    sig ! 4
    waitForResult(received, Seq(0, 1, 4))
  }

  test("Signal - value changes while paused do not update the signal value") {
    val sig = CloseableSourceSignal(0)
    
    sig ! 1
    assert(sig.currentValue.contains(1))
    
    sig.pause()
    sig ! 2
    sig ! 3
    awaitAllTasks
    
    // The signal value should still be 1, not 2 or 3
    assert(sig.currentValue.contains(1))
    
    sig.unpause()
    sig ! 4
    assert(sig.currentValue.contains(4))
  }

  test("Signal - onPause callback is triggered") {
    val sig = CloseableSourceSignal(0)
    val pausedSignal = Signal(false)
    
    sig.onPause { () =>  pausedSignal ! true  }
    
    assert(!pausedSignal.currentValue.contains(true))
    sig.pause()
    waitForResult(pausedSignal, true)
  }

  test("Signal - can pause and unpause multiple times") {
    val sig = CloseableSourceSignal(0)
    val received = Signal(Seq.empty[Int])
    
    sig.foreach { n => received.mutate(_ :+ n) }
    
    // Initial value 0 is sent immediately
    waitForResult(received, Seq(0))
    
    sig ! 1
    waitForResult(received, Seq(0, 1))
    
    sig.pause()
    sig ! 2
    awaitAllTasks
    assert(waitForResult(received, Seq(0, 1)))
    
    sig.unpause()
    sig ! 3
    waitForResult(received, Seq(0, 1, 3))
    
    sig.pause()
    sig ! 4
    awaitAllTasks
    assert(waitForResult(received, Seq(0, 1, 3)))
    
    sig.unpause()
    sig ! 5
    waitForResult(received, Seq(0, 1, 3, 5))
  }

  test("Signal - pausing a SourceSignal prevents value changes") {
    val sig = CloseableSourceSignal(0)
    val received = Signal(Seq.empty[Int])
    
    sig.foreach { n => received.mutate(_ :+ n) }
    
    // Initial value 0 is sent immediately
    waitForResult(received, Seq(0))
    
    sig ! 1
    waitForResult(received, Seq(0, 1))
    
    // Don't use !! for now as it may use a different execution context
    sig.pause()
    assert(sig.isPaused)
    
    sig ! 2
    sig ! 3
    awaitAllTasks
    
    // Values 2 and 3 should not have been received because signal was paused
    assert(waitForResult(received, Seq(0, 1)))
    assert(sig.currentValue.contains(1)) // Value should still be 1
    
    sig.unpause()
    sig ! 4
    waitForResult(received, Seq(0, 1, 4))
  }

  test("Signal - mutate while paused does not change value") {
    val sig = CloseableSourceSignal(0)
    
    sig ! 1
    assert(sig.currentValue.contains(1))
    
    sig.pause()
    val changed = sig.mutate(_ + 1)
    assert(!changed) // mutate should return false when paused
    assert(sig.currentValue.contains(1)) // Value should still be 1
    
    sig.unpause()
    val changed2 = sig.mutate(_ + 1)
    assert(changed2) // mutate should return true now
    assert(sig.currentValue.contains(2))
  }

  // ===== Pause and Close Interaction Tests =====

  // Note: Regular Stream and Signal are not Closeable by default.
  // Only CloseableStream and CloseableSignal (from generators or .closeable) can be closed.
  // The pause/unpause functionality works independently of close functionality.
  
  test("SourceStream - pause and unpause are ignored after close") {
    val src = CloseableSourceStream[Int]()
    val closeableSrc = src.closeable
    
    closeableSrc.close()
    assert(closeableSrc.isClosed)
    
    // pause on a closed stream is ignored
    src.pause()
    assert(!src.isPaused)
    
    // unpause on a closed stream is also ignored
    src.unpause()
    assert(!src.isPaused)
    assert(closeableSrc.isClosed)
  }

  test("SourceStream - pausing then closing - unpause is ignored after close") {
    val src = CloseableSourceStream[Int]()
    val closeableSrc = src.closeable
    
    // Can pause before close
    src.pause()
    assert(src.isPaused)
    
    closeableSrc.close()
    assert(closeableSrc.isClosed)
    
    // unpause after close is ignored - the stream stays paused
    src.unpause()
    assert(src.isPaused)
    assert(closeableSrc.isClosed)
  }

  test("SourceSignal - pause and unpause are ignored after close") {
    val sig = CloseableSourceSignal(0)
    val closeableSig = sig.closeable
    
    closeableSig.close()
    assert(closeableSig.isClosed)
    
    // pause on a closed signal is ignored
    sig.pause()
    assert(!sig.isPaused)
    
    // unpause on a closed signal is also ignored
    sig.unpause()
    assert(!sig.isPaused)
    assert(closeableSig.isClosed)
  }

  test("SourceSignal - pausing then closing - unpause is ignored after close") {
    val sig = CloseableSourceSignal(0)
    val closeableSig = sig.closeable
    
    // Can pause before close
    sig.pause()
    assert(sig.isPaused)
    
    closeableSig.close()
    assert(closeableSig.isClosed)
    
    // unpause after close is ignored - the signal stays paused
    sig.unpause()
    assert(sig.isPaused)
    assert(closeableSig.isClosed)
  }

  test("CloseableStream - can be paused and closed independently") {
    val src = CloseableSourceStream[Int]()
    val closeableSrc = src.closeable
    val received = Signal(Seq.empty[Int])
    
    src.foreach { n => received.mutate(_ :+ n) }
    
    src ! 1
    waitForResult(received, Seq(1))
    
    // Pause the underlying stream
    src.pause()
    assert(src.isPaused)
    
    src ! 2
    awaitAllTasks
    assert(waitForResult(received, Seq(1)))
    
    // Close the closeable wrapper
    closeableSrc.close()
    assert(closeableSrc.isClosed)
    
    src ! 3
    awaitAllTasks
    // Events still blocked by both pause and close
    assert(waitForResult(received, Seq(1)))
    
    // Unpause is ignored because the stream is closed - it stays paused
    src.unpause()
    src ! 4
    awaitAllTasks
    // Still blocked by both pause and close
    assert(waitForResult(received, Seq(1)))
  }

  // ===== Map/FlatMap with Pausability =====

  test("Stream - pausing works through map transformation") {
    val src = CloseableSourceStream[Int]()
    val received = Signal(Seq.empty[Int])
    
    src.map(_ * 2).foreach { n => received.mutate(_ :+ n) }
    
    src ! 1
    waitForResult(received, Seq(2))
    
    src.pause()
    src ! 2
    awaitAllTasks
    assert(waitForResult(received, Seq(2)))
    
    src.unpause()
    src ! 3
    waitForResult(received, Seq(2, 6))
  }

  test("Signal - pausing works through map transformation") {
    val sig = CloseableSourceSignal(0)
    val received = Signal(Seq.empty[Int])
    
    sig.map(_ * 2).foreach { n => received.mutate(_ :+ n) }
    
    // Initial value 0 is mapped to 0
    waitForResult(received, Seq(0))
    
    sig ! 1
    waitForResult(received, Seq(0, 2))
    
    sig.pause()
    sig ! 2
    awaitAllTasks
    assert(waitForResult(received, Seq(0, 2)))
    
    sig.unpause()
    sig ! 3
    waitForResult(received, Seq(0, 2, 6))
  }

  // ===== onPause callback edge cases =====

  test("Stream - all registered onPause callbacks are called") {
    val src = CloseableSourceStream[Int]()
    var firstCalled = false
    var secondCalled = false
    
    src.onPause { () =>  firstCalled = true  }
    src.onPause { () =>  secondCalled = true  }
    
    src.pause()

    assert(firstCalled)
    assert(secondCalled)
  }

  test("Signal - all registered onPause callbacks are called") {
    val sig = CloseableSourceSignal(0)
    var firstCalled = false
    var secondCalled = false
    
    sig.onPause { () =>  firstCalled = true  }
    sig.onPause { () =>  secondCalled = true  }
    
    sig.pause()

    assert(firstCalled)
    assert(secondCalled)
  }

  test("Stream - onPause with no callback set does not throw") {
    val src = CloseableSourceStream[Int]()
    // Don't set any callback
    src.pause() // Should not throw
    assert(src.isPaused)
  }

  test("Signal - onPause with no callback set does not throw") {
    val sig = CloseableSourceSignal(0)
    // Don't set any callback
    sig.pause() // Should not throw
    assert(sig.isPaused)
  }

  // ===== onUnpause callback tests =====

  test("Pausable trait - onUnpause callback is triggered when unpaused") {
    val pausable = new Pausable {}
    var callbackCalled = false
    pausable.onUnpause { () =>  callbackCalled = true  }

    assert(!callbackCalled)
    pausable.pause()
    assert(!callbackCalled)
    pausable.unpause()
    assert(callbackCalled)
  }

  test("Pausable trait - onUnpause callback is not triggered by pause") {
    val pausable = new Pausable {}
    var callbackCalled = false
    pausable.onUnpause { () =>  callbackCalled = true  }

    pausable.pause()
    assert(!callbackCalled)
  }

  test("Pausable trait - onUnpause callback is not triggered when unpause is a no-op") {
    val pausable = new Pausable {}
    var callbackCalled = false
    pausable.onUnpause { () =>  callbackCalled = true  }

    // unpause() without a preceding pause() should do nothing
    pausable.unpause()
    assert(!callbackCalled)
  }

  test("Pausable trait - onUnpause callback is triggered on each separate unpause") {
    val pausable = new Pausable {}
    var callbackCount = 0
    pausable.onUnpause { () =>  callbackCount += 1  }

    pausable.pause()
    pausable.unpause()
    assertEquals(callbackCount, 1)
    pausable.pause()
    pausable.unpause()
    assertEquals(callbackCount, 2)
    pausable.pause()
    pausable.unpause()
    assertEquals(callbackCount, 3)
  }

  test("Pausable trait - all registered onUnpause callbacks run - in no particular order") {
    val pausable = new Pausable {}
    val callOrder = scala.collection.mutable.ListBuffer[String]()

    pausable.onUnpause { () =>  callOrder += "first"  }
    pausable.onUnpause { () =>  callOrder += "second"  }
    pausable.onUnpause { () =>  callOrder += "third"  }

    pausable.pause()
    pausable.unpause()

    // The registry is a set of ids - there is no guaranteed run order
    assertEquals(callOrder.toSet, Set("first", "second", "third"))
  }

  test("Pausable trait - unpause with no onUnpause callback set does not throw") {
    val pausable = new Pausable {}
    pausable.pause()
    pausable.unpause() // Should not throw
    assert(!pausable.isPaused)
  }

  test("Pausable trait - tryUnpause throwing calls onUnpauseFailed with the exception") {
    var caught: Option[Throwable] = None
    val pausable = new Pausable { }
	  pausable.onUnpause { () => throw new RuntimeException("unpause failed") }
	  pausable.onUnpauseFailed { t => caught = Some(t) }

    pausable.pause()
    pausable.unpause()

    assert(caught.exists(_.getMessage.contains("unpause failed")))
  }

  test("Pausable trait - a failed pause rolls back and stays unpaused") {
    val pausable = new Pausable {}
    var caught: Option[Throwable] = None
    pausable.onPause { () =>  throw new RuntimeException("pause failed")  }
    pausable.onPauseFailed { t => caught = Some(t) }

    pausable.pause()

    assert(caught.exists(_.getMessage.contains("pause failed")))
    // the failed pause rolls back the state - the object stays unpaused...
    assert(!pausable.isPaused)
    // ...and the paused signal agrees
    assert(waitForResult(pausable.isPausedSignal, false))
  }

  test("Pausable trait - failed unpause rolls back and stays paused") {
    val pausable = new Pausable { }
    var pauseCount = 0
    pausable.onPause { () =>  pauseCount += 1  }
    pausable.onUnpause { () =>  throw new RuntimeException("unpause failed")  }

    pausable.pause()
    pausable.unpause()
    // The failed unpause rolls back the state: the object is still paused...
    assert(pausable.isPaused)
    assert(waitForResult(pausable.isPausedSignal, true))
    // ...but the pause callbacks must not run again (would cause an endless cycle)
    assertEquals(pauseCount, 1)

    // A subsequent unpause attempt fails again in the same way
    pausable.unpause()
    assert(pausable.isPaused)
    assertEquals(pauseCount, 1)
  }

  test("Stream - onUnpause callback is triggered") {
    val src = CloseableSourceStream[Int]()
    val unpausedSignal = Signal(false)

    src.onUnpause { () =>  unpausedSignal ! true  }

    assert(!unpausedSignal.currentValue.contains(true))
    src.pause()
    assert(!unpausedSignal.currentValue.contains(true))
    src.unpause()
    waitForResult(unpausedSignal, true)
  }

  test("Signal - onUnpause callback is triggered") {
    val sig = CloseableSourceSignal(0)
    val unpausedSignal = Signal(false)

    sig.onUnpause { () =>  unpausedSignal ! true  }

    assert(!unpausedSignal.currentValue.contains(true))
    sig.pause()
    assert(!unpausedSignal.currentValue.contains(true))
    sig.unpause()
    waitForResult(unpausedSignal, true)
  }

  // ===== By-id wiring tests =====

  test("Pausable trait - onPauseId and onUnpauseId attach behaviors from the behavior library") {
    val pausable = new Pausable {}
    var callbackCount = 0
    assert(Behaviors.registerBeh("spec-onpause-byid".beh -> (() => callbackCount += 1)))
    assert(Behaviors.registerBeh("spec-onunpause-byid".beh -> (() => callbackCount += 1)))

    assert(pausable.onPause("spec-onpause-byid".beh))
    assert(pausable.onUnpause("spec-onunpause-byid".beh))
    // unregistered ids are reported and attach nothing
    assert(!pausable.onPause("spec-never-registered-pause".beh))
    assert(!pausable.onUnpause("spec-never-registered-unpause".beh))

    pausable.pause()
    assertEquals(callbackCount, 1)
    pausable.unpause()
    assertEquals(callbackCount, 2)
    // the attached behaviors run on every consecutive pause/unpause, like the directly registered ones
    pausable.pause()
    assertEquals(callbackCount, 3)
  }

  test("Pausable trait - onUnpauseFailedById attaches a failure behavior from the behavior library") {
    var caught: Option[Throwable] = None
    assert(Behaviors.registerFail("spec-onunpausefailed-byid".fail -> ((t: Throwable) => caught = Some(t))))
    val pausable = new Pausable {}
    assert(pausable.onUnpauseFailedId("spec-onunpausefailed-byid".fail))
    pausable.onUnpause { () =>  throw new RuntimeException("unpause failed")  }

    pausable.pause()
    pausable.unpause()
    assert(caught.exists(_.getMessage.contains("unpause failed")))
  }
}
