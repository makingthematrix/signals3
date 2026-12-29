package io.github.makingthematrix.signals3

import io.github.makingthematrix.signals3.Behaviors.TF
import io.github.makingthematrix.signals3.actors.MutableActor
import io.github.makingthematrix.signals3.priv.BehaviorRegistry

import java.util.concurrent.atomic.AtomicBoolean
import scala.concurrent.ExecutionContext
import scala.reflect.ClassTag
import scala.util.chaining.scalaUtilChainingOps

/**
 * A common supertrait for [[CloseableFuture]] and all streams and signals that can be closed at some point,
 * either by the user or by internal logic.
 * Implements automatic cleanup and resource management through the closeable lifecycle.
 */
trait CanBeClosed {
  protected val closed: AtomicBoolean = new AtomicBoolean(false)
  private val registry = BehaviorRegistry("Close")

  /**
   * Checks if the stream/signal is already closed.
   * @return `true` if the stream/signal is already closed, `false` if it's not. Note that if the stream/signal failed,
   *         the result can be unreliable.
   */
  def isClosed: Boolean = closed.get()

  protected def closeAndCheck(): Boolean =
    if (!closed.getAndSet(true)) {
      if (runOnClose()) true
      else {
        closed.set(false)
        false
      }
    } else false

  protected def runOnClose(): Boolean = registry.run()

	protected def runOnClose[Msg : ClassTag, State : ClassTag](actor: MutableActor[Msg, State]): Boolean = 
		registry.run(actor)

	protected def resetOnClose(): Unit = registry.reset()

  /**
   * Registers a block of code that should be called exactly once when the closeable is being closed.
   * The function is registered in [[Behaviors]] under a generated id as a ''temporary'' - it is
   * unregistered from there when the close registry is reset (after the close behaviors have run),
   * not by the run itself.
   *
   * @param f The code to run when the closeable is closed.
   */
  inline final def onClose(f: () => Any): Unit = registry.addTemporary(f)

	inline final def onClose[Msg : ClassTag, State : ClassTag](tf: TF[Msg, State]): Unit = 
		registry.addTemporary(tf)

	/**
   * Registers an already registered close behavior by its id.
   *
   * @param id The id of a [[Behaviors]] behavior.
   * @return `true` if the id was added; `false` if there is no behavior registered under it.
   */
  inline final def onClose(id: BehId | TBehId): Boolean = registry.addId(id)

  /**
   * Registers a failure behavior with a function taking the exception; the function is registered
   * in [[Behaviors]] under a generated id as a ''temporary'' - unregistered only on reset.
   *
   * @param f The function to run when the close fails.
   */
  inline final def onCloseFailed(f: Throwable => Any): Unit = registry.addTemporaryFail(f)

  /**
   * Registers an already registered failure behavior by its id.
   *
   * @param id The id of a [[Behaviors]] failure behavior.
   * @return `true` if the id was added; `false` if there is no failure behavior registered under it.
   */
  inline final def onCloseFailedId(id: FailId): Boolean = registry.addFailId(id)

  final def isClosedSignal(using ExecutionContext): Signal[Boolean] = FlagSignal().tap { signal =>
    if (isClosed) signal.set() else {
      onClose(() => signal.set())
      onCloseFailed(_ => signal.clear())
    }
  }

	inline final def removeOnClose(id: BehId | TBehId): Unit = registry.remove(id)

	// Snapshot of the Close registry ids, for persistence (ActorData).
	protected inline def onCloseIds: Set[BehId | TBehId] = registry.ids
	protected inline def onCloseFailIds: Set[FailId] = registry.failIds
}
