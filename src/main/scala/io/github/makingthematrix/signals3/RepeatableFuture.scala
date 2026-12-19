package io.github.makingthematrix.signals3

import io.github.makingthematrix.signals3.priv.ActuallyCloseable

import java.util.TimerTask
import java.util.concurrent.atomic.AtomicBoolean
import scala.concurrent.{ExecutionContext, Promise}
import scala.concurrent.duration.FiniteDuration
import scala.util.{Failure, Try}

/** The `CloseableFuture[Unit]` returned by [[repeat]] and [[repeatVariant]]. It repeatedly executes the given
	* `body` in intervals returned by the `interval` function, until it is closed.
	*
	* The pending execution can be cancelled and rescheduled with [[RepeatableFuture.restart]] - used e.g. by
	* `GeneratorStream.force` to execute the repeated action immediately and delay the next scheduled execution
	* to a full interval from the moment of the restart. 
	*
	* @param interval        The function returning the delay between each two consecutive executions.
	* @param body            A task repeated every `interval`. If `body` throws an exception, the exception
	*                        will be ignored and the task will be called again, after the next interval.
	*/
final class RepeatableFuture(interval: () => FiniteDuration)(body: => Unit)(using ExecutionContext)
	extends ActuallyCloseable(Promise[Unit]()) with Pausable {
	private inline def sched(t: FiniteDuration): TimerTask = CloseableFuture.schedule(() => onRepeat(), t.toMillis)

	override def pause(): Boolean = if (!isClosed) super.pause() else false
	override def unpause(): Boolean = if (!isClosed) super.unpause() else false

	private val alreadyRunning = AtomicBoolean(false)
	private var task = sched(interval())

	private def onRepeat(): Unit = if (!alreadyRunning.getAndSet(true)){
		Try(body) match {
			case Failure(exception) => Logger.error("RepeatableFuture.onRepeat", "Exception thrown inside repeat", exception)
			case _ =>
		}
		if (!isClosed && !isPaused) task = sched(interval())
		alreadyRunning.set(false)
	}

	/** Cancels the currently pending execution and schedules the next one after the delay returned by
		* `interval`. Does nothing if the future is already closed. */
	def restart(): Unit = if (!isClosed && !isPaused && !alreadyRunning.getAndSet(true)) {
		task.cancel()
		task = sched(interval())
		alreadyRunning.set(false)
	}

	override def closeAndCheck(): Boolean = {
		task.cancel()
		super.closeAndCheck()
	}

	onPause(() => if (!alreadyRunning.getAndSet(true)) {
		task.cancel()
		alreadyRunning.set(false)
	})

	onUnpause(() => if(!alreadyRunning.getAndSet(true)) {
		task = sched(interval())
		alreadyRunning.set(false)
	})
}
