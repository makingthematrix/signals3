package io.github.makingthematrix.signals3.actors

import io.github.makingthematrix.signals3.Behaviors.TF
import io.github.makingthematrix.signals3.actors.LogActor.LogMsg
import io.github.makingthematrix.signals3.priv.BehaviorRegistry
import io.github.makingthematrix.signals3.{BehId, FailId, PBehId, SourceStream, TBehId}

import scala.reflect.ClassTag

/**
	* A trait representing a mutable actor, which is an extension of the `Actor` trait. This actor
	* allows dynamic modification of its internal state and behavior at runtime. It introduces methods
	* to update the actor's final behavior, heartbeat strategy, and state, as well as to add or remove
	* behaviors dynamically.
	*
	* Mainly used by the `Behavior` functions.
	*
	* @tparam Msg   The declared regular-message protocol; see Message types in [[Actor]].
	* @tparam State The type of the internal state
	*/
trait MutableActor[Msg : ClassTag, State : ClassTag] extends Actor[Msg, State]{
	/**
		* Enables the behavior method to alter the actor's state
		*
		* @param newState the new state of the actor
		*/
	def state_=(newState: State): Unit

	/** The **optional** output stream that may be used by the behaviors to push out a new response.
		*
		* "Optional" is a keyword here. It's totally up to a behavior if it decides to send a response to `out`.
		* You may build your actor in such a way that it operates solely on the `in` and `out` streams, you can forget
		* about them, or you can do anything in-between.
		*
		* In `MutableActor` the type of `out` changes to `SourceStream[Msg]` so that the behavior may send a response to it.
		*/
	override def out: SourceStream[Msg]

	// `onBeat` is a recurring event (it can happen many times), so - unlike the one-shot lifecycle
	// events - none of its behaviors are ever unregistered automatically; see `priv.BehaviorRegistry`
	// for the general rules. As everywhere else, the beat registry stores only ids; the functions
	// live in `Behaviors` and are retrieved by the id at the moment of the run. The ids are kept in
	// a `mutable.HashSet`: an id is present at most once (attaching it again is silently ignored)
	// and there is no guaranteed run order of the behaviors.
	private val registry = BehaviorRegistry("Beat")
	
	/**
		* Runs all the beat behaviors, at every heartbeat of the actor, inside a single try-catch
		* (in no particular order). The functions are fetched from [[Behaviors]] by the stored ids
		* at the moment of the run; an id whose function is no longer registered is silently skipped.
		*
		* @return `true` if all the behaviors run successfully; `false` if one of them threw an exception -
		*         in that case all the failure behaviors are run with the exception (and, again, an
		*         unregistered failure id is silently skipped).
		*/
	protected final inline def runOnBeat(): Boolean = registry.run(this)

	/**
		* Registers a beat behavior: the function is registered in [[io.github.makingthematrix.signals3.Behaviors]]
		* under a generated id and that id is added to the actor's beat registry. It will run at every
		* heartbeat of the actor. Note the explicit `() => Any` parameter: an actor-taking function
		* passed here would be evaluated once and silently discarded - use [[onBeatTF]] for those.
		*
		* @param f The function to run at every heartbeat.
		* @return The generated id of the registered function - save it to unregister the function
		*         in [[io.github.makingthematrix.signals3.Behaviors]] manually, if you ever need to.
		*/
	inline final def onBeat(f: () => Any): BehId = registry.add(f)

	/**
		* Registers a beat behavior: the actor-taking function is adapted (with `this` as the argument)
		* into a plain function registered in [[io.github.makingthematrix.signals3.Behaviors]] under
		* a generated id, and that id is added to the actor's beat registry. It will run at every
		* heartbeat of the actor.
		*
		* @param tf The function to run at every heartbeat - it takes this actor.
		* @return The generated id of the registered function - save it to unregister the function
		*         in [[io.github.makingthematrix.signals3.Behaviors]] manually, if you ever need to.
		*/
	inline final def onBeat(tf: TF[Msg, State]): TBehId = registry.add(tf)
	/**
		* Attaches an already registered beat behavior by its id. The behavior can be shared with
		* other actors - unregistering it stays in the hands of whoever registered it.
		*
		* This method deliberately accepts only [[TBehId]] (total/actor-taking behaviors), not
		* [[BehId]] (plain `() => Any` functions). Plain functions are registered through the
		* [[onBeat(f: () => Any)]] sugar which generates the id at registration time — there is
		* no use case for re-attaching a plain function by id, since it carries no actor reference
		* and cannot be meaningfully shared. Actor-taking functions, on the other hand, are the
		* primary shared beat behavior and are re-attached by id here and during persistence
		* recovery.
		*
		* @param id The id of a [[Behaviors]] total behavior.
		* @return `true` if the id was added; `false` if there is no total behavior registered under it.
		*/
	inline final def onBeat(id: TBehId): Boolean = registry.addId(id)

	/**
		* Registers a failure behavior which runs if a beat behavior throws an exception.
		* The exception prevents the remaining beat behaviors from running.
		*
		* @param f The function taking the exception.
		* @return The generated id of the registered function - save it to `Behaviors.unregister` the
		*         function manually, if you ever need to.
		*/
	inline final def onBeatFailed(f: Throwable => Any): FailId = registry.addFail(f)

	/**
		* Attaches an already registered failure behavior by its id.
		*
		* @param id The id of a [[Behaviors]] failure behavior.
		* @return `true` if the id was added; `false` if there is no failure behavior registered under it.
		*/
	final def onBeatFailedId(id: FailId): Boolean = registry.addFailId(id)

	/**
		* Removes all behavior and failure ids from the actor's beat registry: until new ones are added,
		* the actor beats empty. The functions registered in [[Behaviors]] - including the ones generated
		* by [[onBeat]] - stay there: their ids may be shared with other actors (`AddOnBeat` can serve
		* several of them), so this method never unregisters anything.
		*/
	inline final def resetOnBeat(): Unit = registry.reset()

	inline final def removeOnBeat(id: TBehId): Unit = registry.remove(id)

	// Snapshot of the Beat registry ids, for persistence (ActorData).
	protected inline def onBeatIds: Set[BehId | TBehId] = registry.ids
	protected inline def onBeatFailIds: Set[FailId] = registry.failIds

	/**
		* Sets the partial behavior which handles the incoming messages.
		* The behavior - a partial function registered in [[Behaviors]] - is not stored here:
		* the actor keeps only the id, and the function is retrieved from `Behaviors` at the moment
		* a message is given to it. Setting a behavior pushes its id onto the actor's behavior stack;
		* the top of the stack is the current behavior. The previous behaviors stay on the stack -
		* they can be returned to with [[unwindBehavior]]. Setting the current behavior again is a no-op.
		*
		* @param id The id of a behavior registered in [[Behaviors]].
		*/
	protected[actors] def setBehavior(id: PBehId): Unit

	/**
		* Unwinds the actor's behavior stack: the current behavior is popped and the previously set
		* one becomes current again. An actor with an empty stack has no current behavior and receives
		* no message processing until a behavior is set again; unwinding an empty stack is a silent no-op.
		*/
	protected[actors] def unwindBehavior(): Unit

	/** Looks up a direct child by id and declared protocol. Use the child's `Msg` (the root of
	  * a hierarchy); a missing id or unequal `ClassTag` gives `None`. */
	def getChild[M : ClassTag](childId: ActorId): Option[ActorRef[M]]

	/**
		* Sends a log message to the log actor of this actor's system.
		*
		* The message is wrapped in [[SystemMsg.WrappedMsg]] and sent to the actor's system with the tag
		* [[ActorTag.Log]]; the system routes it to the actor registered with that tag - by convention,
		* a [[LogActor]] - which hands the message over to [[Logger]] to be printed out or saved to a file.
		* An actor with no system silently drops the message; a system with no actor registered with
		* the `Log` tag reports the message as unhandled.
		*
		* @param msg the log message with its level
		* @param tryFallback in case the implementing logic decides it can't log the message the usual way, 
		*                    this flag informs it if it's allowed to use a fallback method (whatever it is;
		*                    usually it will be a direct call to Logger)
		*/
	protected[actors] def log(msg: LogMsg, tryFallback: Boolean = false): Unit
	
	/** Sends an error-level log message to the log actor of this actor's system; see [[log]].
		*
		* @param str the text of the message
		* @param error a Throwable
		*/
	inline protected[actors] def logError(str: String, error: Throwable, tryFallback: Boolean): Unit = log(LogMsg.Error(id, str, Some(error)), tryFallback)
	inline protected[actors] def logError(str: String, error: Throwable): Unit = log(LogMsg.Error(id, str, Some(error)))
	inline protected[actors] def logError(str: String, tryFallback: Boolean): Unit = log(LogMsg.Error(id, str), tryFallback)
	inline protected[actors] def logError(str: String): Unit = log(LogMsg.Error(id, str))

	/** Sends a warn-level log message to the log actor of this actor's system; see [[log]].
		*
		* @param str the text of the message
		*/
	inline protected[actors] def logWarn(str: String, tryFallback: Boolean = false): Unit = log(LogMsg.Warn(id, str), tryFallback)

	/** Sends an info-level log message to the log actor of this actor's system; see [[log]].
		*
		* @param str the text of the message
		*/
	inline protected[actors] def logInfo(str: String, tryFallback: Boolean = false): Unit = log(LogMsg.Info(id, str), tryFallback)

	/** Sends a debug-level log message to the log actor of this actor's system; see [[log]].
		*
		* @param str the text of the message
		*/
	inline protected[actors] def logDebug(str: String, tryFallback: Boolean = false): Unit = log(LogMsg.Debug(id, str), tryFallback)

	/** Sends a trace-level log message to the log actor of this actor's system; see [[log]].
		* Like debug, it is dropped by the log actor unless debug logging was enabled on it -
		* trace is the more verbose of the two levels.
		*
		* @param str the text of the message
		*/
	inline protected[actors] def logTrace(str: String, tryFallback: Boolean = false): Unit = log(LogMsg.Trace(id, str), tryFallback)

	/** Looks up an actor ref in this actor's system by id and declared protocol.
	  * Use the target's `Msg` (the root of a hierarchy); a missing id, unequal `ClassTag`,
	  * or an actor with no system gives `None`. */
	def getRef[M : ClassTag](actorId: ActorId): Option[ActorRef[M]]
	def getRef[M : ClassTag](tags: Set[ActorTag]): Option[ActorRef[M]]
	def getRefs[M : ClassTag](tags: Set[ActorTag]): Set[ActorRef[M]]
}
