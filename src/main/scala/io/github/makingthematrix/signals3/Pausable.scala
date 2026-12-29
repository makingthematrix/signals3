package io.github.makingthematrix.signals3

import io.github.makingthematrix.signals3.Behaviors.TF
import io.github.makingthematrix.signals3.actors.MutableActor
import io.github.makingthematrix.signals3.priv.BehaviorRegistry

import java.util.concurrent.atomic.AtomicBoolean
import scala.concurrent.ExecutionContext
import scala.reflect.ClassTag
import scala.util.chaining.scalaUtilChainingOps

trait CanBePaused {
	protected val paused: AtomicBoolean = new AtomicBoolean(false)

	// Pausing and unpausing are recurring events (they can happen many times), so a run never
	// unregisters anything; the temporary ids are unregistered only when a registry is reset
	// (on close/shutdown) - see `BehaviorRegistry` for the details.
	private val pauseRegistry = BehaviorRegistry("Pause")
	private val unpauseRegistry = BehaviorRegistry("Unpause")

	def isPaused: Boolean = paused.get()

	protected def runOnPause(): Boolean = pauseRegistry.run()

	protected def runOnPause[Msg : ClassTag, State : ClassTag](actor: MutableActor[Msg, State]): Boolean = pauseRegistry.run(actor)
	
	protected def resetOnPause(): Unit = pauseRegistry.reset()

	/**
		* Registers a pause behavior: the block of code will run every time this object is paused.
		* The function is registered in [[Behaviors]] under a generated id as a ''temporary'' -
		* it stays registered across pauses and is unregistered only when the registry is reset
		* (on close/shutdown).
		*
		* @param f The code to run on pause.
		*/
	inline final def onPause(f: () => Any): Unit = pauseRegistry.addTemporary(f)

	inline final def onPause[Msg : ClassTag, State : ClassTag](tf: TF[Msg, State]): Unit = pauseRegistry.addTemporary(tf)

	/**
		* Registers an already registered pause behavior by its id.
		*
		* @param id The id of a [[Behaviors]] behavior.
		* @return `true` if the id was added; `false` if there is no behavior registered under it.
		*/
	inline final def onPause(id: BehId | TBehId): Boolean = pauseRegistry.addId(id)
	
	/**
		* Registers a failure behavior with a function taking the exception; the function is registered
		* in [[Behaviors]] under a generated id as a ''temporary'' - unregistered only on reset.
		*
		* @param f The function to run when pausing fails.
		*/
	inline final def onPauseFailed(f: Throwable => Any): Unit = pauseRegistry.addTemporaryFail(f)
	
	/**
		* Registers an already registered failure behavior by its id.
		*
		* @param id The id of a [[Behaviors]] failure behavior.
		* @return `true` if the id was added; `false` if there is no failure behavior registered under it.
		*/
	inline final def onPauseFailedId(id: FailId): Boolean = pauseRegistry.addFailId(id)

	protected def runOnUnpause(): Boolean = unpauseRegistry.run()

	protected def runOnUnpause[Msg : ClassTag, State : ClassTag](actor: MutableActor[Msg, State]): Boolean = unpauseRegistry.run(actor)
	
	protected def resetOnUnpause(): Unit = unpauseRegistry.reset()
	
	/**
		* Registers an unpause behavior: the block of code will run every time this object is unpaused.
		* The function is registered in [[Behaviors]] under a generated id as a ''temporary'' -
		* it stays registered across unpauses and is unregistered only when the registry is reset
		* (on close/shutdown).
		*
		* @param f The code to run on unpause.
		*/
	inline final def onUnpause(f: () => Any): Unit = unpauseRegistry.addTemporary(f)

	inline final def onUnpause[Msg : ClassTag, State : ClassTag](tf: TF[Msg, State]): Unit = unpauseRegistry.addTemporary(tf)

	/**
		* Registers an already registered unpause behavior by its id.
		*
		* @param id The id of a [[Behaviors]] behavior.
		* @return `true` if the id was added; `false` if there is no behavior registered under it.
		*/
	inline final def onUnpause(id: BehId | TBehId): Boolean = unpauseRegistry.addId(id)
	
	/**
		* Registers a failure behavior with a function taking the exception; the function is registered
		* in [[Behaviors]] under a generated id as a ''temporary'' - unregistered only on reset.
		*
		* @param f The function to run when unpausing fails.
		*/
	inline final def onUnpauseFailed(f: Throwable => Any): Unit = unpauseRegistry.addTemporaryFail(f)
	
	/**
		* Registers an already registered failure behavior by its id.
		*
		* @param id The id of a [[Behaviors]] failure behavior.
		* @return `true` if the id was added; `false` if there is no failure behavior registered under it.
		*/
	inline final def onUnpauseFailedId(id: FailId): Boolean = unpauseRegistry.addFailId(id)

	final def isPausedSignal(using ExecutionContext): Signal[Boolean] = FlagSignal().tap { signal =>
		if (isPaused) signal.set() else signal.clear()
		onPause(() => signal.set())
		onPauseFailed(_ => signal.clear())
		onUnpause(() => signal.clear())
		onUnpauseFailed(_ => signal.set())
	}
	
	inline final def removeOnPause(id: BehId | TBehId): Unit = pauseRegistry.remove(id)
	inline final def removeOnUnpause(id: BehId | TBehId): Unit = unpauseRegistry.remove(id)
	inline final def remove(id: BehId): Unit = { pauseRegistry.remove(id); unpauseRegistry.remove(id) }

	// Snapshots of the Pause/Unpause registry ids, for persistence (ActorData).
	protected inline def onPauseIds: Set[BehId | TBehId] = pauseRegistry.ids
	protected inline def onUnpauseIds: Set[BehId | TBehId] = unpauseRegistry.ids
	protected inline def onPauseFailIds: Set[FailId] = pauseRegistry.failIds
	protected inline def onUnpauseFailIds: Set[FailId] = unpauseRegistry.failIds
}

trait Pausable extends CanBePaused {
	def pause(): Boolean =
		if (!paused.getAndSet(true)) {
			if (runOnPause()) true else {
				paused.set(false)
				false
			}
		} else false

	def unpause(): Boolean =
		if (paused.getAndSet(false)) {
			if (runOnUnpause()) true else {
				paused.set(true)
				false
			}
		} else false
}
