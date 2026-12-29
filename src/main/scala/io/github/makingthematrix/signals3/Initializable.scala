package io.github.makingthematrix.signals3

import io.github.makingthematrix.signals3.Behaviors.TF
import io.github.makingthematrix.signals3.actors.MutableActor
import io.github.makingthematrix.signals3.priv.BehaviorRegistry

import java.util.concurrent.atomic.AtomicBoolean
import scala.concurrent.ExecutionContext
import scala.reflect.ClassTag
import scala.util.chaining.scalaUtilChainingOps

trait CanBeInitialized {
	protected val initialized: AtomicBoolean = new AtomicBoolean(false)
	private val registry = BehaviorRegistry("Init")
	
	/**
		* Returns whether the actor is initialized or not.
		* Before initialization, the actor cannot receive messages.
		*/
	def isInitialized: Boolean = initialized.get()
	
	/**
		* Registers an initialization behavior: the block of code will run when the actor is initialized,
		* exactly once. The function is registered in [[Behaviors]] under a generated id as a
		* ''temporary'' - it is unregistered from there when the registry is reset (on close/shutdown),
		* not after the run.
		*
		* @param f The code to run on initialization.
		*/
	inline final def onInit(f: () => Any): Unit = registry.addTemporary(f)

	inline final def onInit[Msg : ClassTag, State : ClassTag](tf: TF[Msg, State]): Unit = registry.addTemporary(tf)
	
	/**
		* Registers an already registered initialization behavior by its id.
		*
		* @param id The id of a [[Behaviors]] behavior.
		* @return `true` if the id was added; `false` if there is no behavior registered under it.
		*/
	inline final def onInit(id: BehId | TBehId): Boolean = registry.addId(id)

	protected def runOnInit(): Boolean = registry.run()

	protected def runOnInit[Msg : ClassTag, State : ClassTag](actor: MutableActor[Msg, State]): Boolean = registry.run(actor)

	protected def resetOnInit(): Unit = registry.reset()

	// Snapshot of the Init registry ids, for persistence (ActorData).
	protected inline def onInitIds: Set[BehId | TBehId] = registry.ids
	protected inline def onInitFailIds: Set[FailId] = registry.failIds
	
	/**
		* Registers a failure behavior with a function taking the exception; the function is registered
		* in [[Behaviors]] under a generated id as a ''temporary'' - unregistered only on reset.
		*
		* @param f The function to run when the initialization fails.
		*/
	inline final def onInitFailed(f: Throwable => Any): Unit = registry.addTemporaryFail(f)
	
	/**
		* Registers an already registered failure behavior by its id.
		*
		* @param id The id of a [[Behaviors]] failure behavior.
		* @return `true` if the id was added; `false` if there is no failure behavior registered under it.
		*/
	inline final def onInitFailedId(id: FailId): Boolean = registry.addFailId(id)

	final def isInitializedSignal(using ExecutionContext): Signal[Boolean] = FlagSignal().tap { signal =>
		if (isInitialized) signal.set()
		else {
			onInit(() => signal.set())
			onInitFailed(_ => signal.clear())
		}
	}

	inline final def removeOnInit(id: BehId | TBehId): Unit = registry.remove(id)
}

trait Initializable extends CanBeInitialized {
	def initialize(): Boolean = if (!initialized.getAndSet(true)) {
		if (runOnInit()) true else {
			initialized.set(false)
			false
		}
	} else false
}
