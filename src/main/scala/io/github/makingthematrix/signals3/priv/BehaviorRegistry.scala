package io.github.makingthematrix.signals3.priv

import io.github.makingthematrix.signals3.{BehId, Behaviors, FailId, Logger, TBehId}
import io.github.makingthematrix.signals3.Behaviors.TF
import io.github.makingthematrix.signals3.actors.ActorId.*
import io.github.makingthematrix.signals3.actors.MutableActor

import java.util.concurrent.ConcurrentHashMap
import scala.jdk.CollectionConverters.*
import scala.reflect.ClassTag
import scala.util.chaining.scalaUtilChainingOps
import scala.util.control.NonFatal

/**
	* A registry of behaviors of a single lifecycle event, with their failure counterparts.
	*
	* The traits which implement the lifecycle events - `CanBeClosed`, `CanBePaused`, and `CanBeInitialized`,
	* - keep one instance of this registry per event:  for onClose`,
	* `onPause`, `onUnpause`, and `onInit`.
	*
	* The registry stores ''only the ids'' of the behaviors. The functions live in [[Behaviors]]:
	* a function is always registered there first, and this registry then only keeps the id, retrieving
	* the function by the id at the moment the event fires.
	*
	* The `Fail` behaviors are stored in the same registry as the behaviors of the event they guard: if one
	* of the behaviors throws an exception, the remaining behaviors are not run and all the `Fail` behaviors
	* are invoked with the exception instead.
	*
	* A behavior id attached to the registry but no longer registered in [[Behaviors]] when the event fires
	* is reported and removed from the registry: it is dead weight - the function is gone - and its silent
	* skipping would be an invisible misconfiguration.
	*
	* The ids of the behaviors are kept in concurrent sets (`ConcurrentHashMap.newKeySet`): an id is present
	* at most once (attaching it again is silently ignored), an event can fire - iterate the sets - while
	* other threads register, and there is ''no guaranteed run order'' of the behaviors
	* of one event.
	*
	* '''Registration and cleanup:''' registration is explicit. `addId`/`addFailId` attach a function
	* registered beforehand in [[Behaviors]] - such a function is never unregistered here automatically:
	* the user may share its id with other registries or objects, and they decide when to unregister it.
	* `add`, `addTemporary`, `addFail`, and `addTemporaryFail` register a fresh function in [[Behaviors]]
	* under a newly generated id (the plain forms `add`/`addFail` return the id, so it can be
	* unregistered manually whenever needed; the `addTemporary` forms return `Unit`).
	*
	* '''Temporaries:''' ids registered by `addTemporary`/`addTemporaryFail` are marked as temporary.
	* A run of the event never unregisters anything - the events can be recurring (pause, beat) and
	* fire many times. The temporary ids are unregistered from [[Behaviors]] only by `reset`: the
	* lifecycle owner resets its registries when the object is closed or shut down, which is when the
	* temporary closures - bound to that object - die. Until then they stay registered.
	*/
private[signals3] final class BehaviorRegistry(name: String) {
	// The sets of the behavior and failure ids. A set can't hold a duplicate, so attaching
	// an already attached id is silently ignored. The sets are concurrent: the event can fire - iterate
	// them - while other threads register; the iteration is weakly consistent (it may miss an id added
	// in the middle of the run - such an id simply runs at the next firing of the event).
	// There is no run order of the behaviors.
	private val behs = ConcurrentHashMap.newKeySet[BehId | TBehId]()
	private val fails = ConcurrentHashMap.newKeySet[FailId]()

	// An immutable snapshot of the behavior ids currently attached to this registry,
	// EXCLUDING temporary ids. Temporary behaviors are bound to the original
	// actor instance — their closures capture `this`. Persisting them would re-attach
	// the original actor's closures to a recovered actor (a cross-actor bug).
	// Only id-based registrations (addId) survive persistence.
	// Weakly consistent: may miss an id added concurrently - acceptable for a persistence snapshot.
	// Used by the persistence feature (ActorData) to capture the lifecycle behavior ids.
	inline def ids: Set[BehId | TBehId] = behs.asScala.toSet.filterNot(temporary.contains)

	// An immutable snapshot of the failure behavior ids currently attached to this registry,
	// EXCLUDING temporary ids. Same rationale as `ids` — temporary fail handlers are bound
	// to the original actor instance.
	// Same consistency guarantees as `ids`.
	inline def failIds: Set[FailId] = fails.asScala.toSet.filterNot(temporary.contains)
	// The ids registered by `addTemporary`/`addTemporaryFail`. They are the only ids unregistered
	// from Behaviors automatically - by `reset()`, when the lifecycle owner cleans up (close/shutdown).
	// Everything else stays there until the user unregisters it manually.
	private val temporary = ConcurrentHashMap.newKeySet[BehId | TBehId | FailId]()

	/**
		* Registers the given block of code in [[Behaviors]] under a newly generated
		* id and adds that id to the registry.
		*
		* @param f The code to run when the lifecycle event fires.
		* @return The generated id of the registered function.
		*/
	def add(f: () => Any): BehId = Behaviors.registerF(f, s"on$name-").tap { id => behs.add(id) }
	
	/**
		* Registers the given block of code in [[Behaviors]] under a newly generated id, adds that id to
		* the registry, and marks it as ''temporary'': the function stays registered across runs and is
		* unregistered from [[Behaviors]] only by `reset` - when the lifecycle owner cleans up
		* (close/shutdown).
		*
		* @param f The code to run when the lifecycle event fires.
		*/
	def addTemporary(f: () => Any): Unit = {
		val id = Behaviors.registerF(f, s"on$name-")
		behs.add(id)
		temporary.add(id)
	}

	def add[Msg : ClassTag, State : ClassTag](tf: TF[Msg, State]): TBehId =
		Behaviors.registerTF(tf, s"on$name-").tap { id => behs.add(id) }

	def addTemporary[Msg : ClassTag, State : ClassTag](tf: TF[Msg, State]): Unit = {
		val id = Behaviors.registerTF(tf, s"on$name-")
		behs.add(id)
		temporary.add(id)
	}

	/**
		* Adds the id of an already registered behavior. It can be the id of a plain behavior
		* ([[Behaviors.getBeh]]) or of a total behavior which takes the actor
		* ([[Behaviors.getTBeh]] - registered e.g. by the `TF` variants of the `on*` methods);
		* the `run(actor)` variant applies the latter with the actor at the moment of the run.
		* An id of any other kind can also be attached, but it will never run (it is silently skipped).
		*
		* @param id The id of a behavior registered in [[Behaviors]] - for example, one shared by
		*           several objects to make them all run the same behavior.
		* @return `true` if the id was added; `false` if there is no behavior registered under it
		*         in [[Behaviors]].
		*/
	def addId(id: BehId | TBehId): Boolean =
		if (Behaviors.isRegistered(id)) {
			behs.add(id)
			true
		} else false

	/**
		* Registers the given function in [[Behaviors]] under a newly generated
		* id and adds that id to the registry.
		*
		* @param f The function to run if the lifecycle event fails.
		* @return The generated id of the registered function.
		*/
	def addFail(f: Throwable => Any): FailId =
		Behaviors.registerFailCase(f, s"on${name}Failed-").tap { id => fails.add(id) }

	/**
		* Registers the given function in [[Behaviors]] under a newly generated id, adds that id to the
		* registry, and marks it as ''temporary'': the function stays registered across runs and is
		* unregistered from [[Behaviors]] only by `reset`.
		*
		* @param f The function to run if the lifecycle event fails.
		*/
	def addTemporaryFail(f: Throwable => Any): Unit = {
		val id = Behaviors.registerFailCase(f, s"on${name}Failed-")
		fails.add(id)
		temporary.add(id)
	}

	/**
		* Adds the id of an already registered failure behavior.
		*
		* @param id The id of a failure behavior registered in [[Behaviors]].
		* @return `true` if the id was added; `false` if there is no failure behavior registered under it
		*         in [[Behaviors]].
		*/
	def addFailId(id: FailId): Boolean = Behaviors.getFail(id) match {
		case Some(_) => fails.add(id); true
		case None    => false
	}

	/**
		* Runs all the behaviors of this registry, in no particular order, inside a single
		* try-catch. Each behavior's function is fetched from [[Behaviors]] by the stored id at the moment
		* of the run; an id whose function is no longer registered (or, for an actor's event, was registered
		* with different message and state types) is reported and removed from the registry. The first
		* behavior that throws prevents the remaining ones from running.
		*
		* Only ''non-fatal'' exceptions count as a failed run: they are passed to all the failure behaviors
		* of the registry (each guarded individually - a failing failure handler is reported and does not
		* stop the remaining ones). A fatal exception (`OutOfMemoryError`, `LinkageError`, ...) is not
		* caught: it propagates to the caller, the failure behaviors are not run, and no ids are
		* unregistered - a run never unregisters anything, only `reset` does - so the event can be
		* retried once the JVM is healthy.
		*
		* @return `true` if all the behaviors run successfully; `false` if one of them threw a non-fatal
		*         exception - in that case all the failure behaviors of the registry are run with the
		*         exception (a failure id no longer registered in [[Behaviors]] is, again, reported
		*         and removed).
		*/
	def run(): Boolean = try {
		behs.asScala.foreach { id =>
			val beh = Behaviors.getBeh(id.asInstanceOf[BehId])
			if (beh.isDefined) beh.foreach(_.f()) else {
				Logger.error("BehaviorRegistry", s"Behavior $id was either wrong-typed or unregistered but not removed from the registry $name.")
				remove(id)
			}
		}
		true
	} catch { case NonFatal(t) => runFails(t); false }

	def run[Msg : ClassTag, State : ClassTag](actor: MutableActor[Msg, State]): Boolean = try {
		behs.asScala.foreach { id =>
			val tf = Behaviors.getTBeh[Msg, State](id.asInstanceOf[TBehId])
			if (tf.isDefined) tf.foreach(_.tf(actor)) else {
				val beh = Behaviors.getBeh(id.asInstanceOf[BehId])
				if (beh.isDefined) beh.foreach(_.f()) else {
					Logger.error(actor.id.str, s"Behavior $id was either wrong-typed or unregistered but not removed from the registry $name.")
					remove(id)
				}
			}
		}
		true
	} catch { case NonFatal(t) => runFails(t); false }

	// Runs every failure behavior with the given exception. Each invocation is guarded individually:
	// a failure handler which throws a non-fatal exception is reported and does not stop the remaining
	// handlers - they are the last line of defense and must all get their chance. A fatal exception
	// from a handler propagates, like from the behaviors themselves.
	private def runFails(t: Throwable): Unit = {
		// with no failure handler at all the exception would be invisible - report it
		if (fails.isEmpty) Logger.error("BehaviorRegistry", s"The event $name failed and no failure handler is registered in its registry", t)
		fails.asScala.foreach { id =>
			val failOpt = Behaviors.getFail(id)
			if (failOpt.isDefined) failOpt.foreach { fail =>
				try fail.f(t) catch {
					case NonFatal(t2) => Logger.error("BehaviorRegistry", s"$name failure handler with id $id failed", t2)
					case t2           => throw t2
				}
			} else {
				Logger.error("BehaviorRegistry", s"Fail $id was unregistered but not removed from the registry $name.")
				remove(id)
			}
		}
	}

	/**
		* Removes all behavior and failure ids from this registry and unregisters the ''temporary'' ids
		* from [[Behaviors]] - their functions are bound to the lifecycle owner and die with it.
		* Id-attached functions (`addId`/`addFailId`) stay registered in [[Behaviors]]: the user may
		* share their ids with other registries or objects, and they decide when to unregister them.
		*/
	def reset(): Unit = {
		behs.clear()
		fails.clear()
		temporary.asScala.foreach(Behaviors.unregister)
		temporary.clear()
	}

	def remove(id: BehId | TBehId | FailId): Unit = {
		behs.remove(id)
		fails.remove(id)
		if (temporary.contains(id)) Behaviors.unregister(id)
		temporary.remove(id)
	}
}
