package io.github.makingthematrix.signals3.actors

import io.github.makingthematrix.signals3.Behaviors.PF
import io.github.makingthematrix.signals3.actors.Actor.unhandledMsg
import io.github.makingthematrix.signals3.actors.ActorPath.Direct
import io.github.makingthematrix.signals3.actors.LogActor.LogMsg
import io.github.makingthematrix.signals3.actors.SystemMsg.WrappedMsg
import io.github.makingthematrix.signals3.{BehId, Behaviors, CanBeClosed, CanBeInitialized, CanBePaused, CloseableFuture, DispatchQueue, FailId, PBehId, SourceStream, Stream, TBehId}

import scala.Conversion.into
import scala.annotation.static
import scala.concurrent.ExecutionContext
import scala.concurrent.duration.DurationLong
import scala.reflect.ClassTag
import scala.util.chaining.*
import scala.util.{Failure, Success}

/**
	* A lightweight actor that can be used to process messages asynchronously.
	*
	* The Actor model provides a way to create concurrent and distributed systems by encapsulating state
	* and behavior into individual actors that communicate with each other through message passing.
	*
	* Traditionally, an actor sits on top of a given component: a database, a file system, or a network connection,
	* and acts as a gateway between them. But in some projects, we try to use them to model small, independent entities,
	* like NPCs in games, neurons in artificial neural networks, cells in cellular automata, or individual nodes in
	* simulations of distributed systems.
	*
	* This implementation is designed to be lightweight and easy to use, with a focus on simplicity and performance, so
	* that it might make sense in both those use cases: as a big gateway between components, or as a small, independent entity.
  *
	* ## Message types
	*
	* Use a non-generic enum for a protocol with several messages, a sealed trait with case classes or
	* objects, or a single case class for one message shape. Actors exchanging a hierarchy declare its
	* root as `Msg`, not one case. For example, an actor of `Shape` accepts `Circle(1)`; a wrapped send
	* must also declare `Shape`, as in `actor.inform[Shape](Circle(1), path)`.
	*
	* Lookup and wrapped delivery compare declared `ClassTag`s for equality, not assignability. They
	* cannot distinguish `List[Int]` from `List[String]` after erasure. Avoid parameterized protocols,
	* `Any`/`AnyRef`, and open hierarchies. Plain values are useful when their meaning is unambiguous:
	* `Unit` for a trigger, a number for a measurement, `Boolean` for a switch, or `String` for text.
	*
	* @tparam Msg The declared regular-message protocol (see Message types above).
	* @tparam State The type of the internal state
	*/
trait Actor[Msg, State] extends CanBeClosed with CanBePaused with CanBeInitialized {
	/**
		* The actor's unique identifier.
		*/
	val id: ActorId

	/** The input stream for handling incoming messages of type `Msg`.
		*
		* You can send messages directly to the actor, using "!" (bang) and "?" (ask) operators.
		* But if the messages are the result of event streams operations (e.g. they are coming from the http endpoints)
		* it might be more convinient to pipe them automatically to the exposed "in" stream.
		*
		* @see [[Stream.pipeTo]]
		*/
	def in: SourceStream[Msg]

	/** The **optional** output stream that may be used by the behaviors to push out a new response.
		*
		* "Optional" is a keyword here. It's totally up to a behavior if it decides to send a response to `out`.
		* You may build your actor in such a way that it operates solely on the `in` and `out` streams, you can forget
		* about them, or you can do anything in-between.
		*/
	def out: Stream[Msg]
	
	/**
		* Sends a system message to the actor, expecting a response in the form of a `CloseableFuture`.
		*
		* @param actorPath the destination; the one-argument overload addresses this actor.
		* @return the system reply, or a failed future if the request fails.
		*/
	def ask(msg: SystemMsg, actorPath: ActorPath): CloseableFuture[SystemMsg]
	inline def ask(msg: SystemMsg): CloseableFuture[SystemMsg] = ask(msg, ActorPath.Direct)
	inline def ?(msg: SystemMsg): CloseableFuture[SystemMsg] = ask(msg)

	/**
		* Sends a message to the actor, expecting a response in the form of a `CloseableFuture`.
		*
		* This is a direct way to send a message to the actor a request a response. The message will be processed asynchronously,
		* depending on the heartbeat strategy. When it is processed, the result will be sent back to the sender as the result
		* of the associated `CloseableFuture`. The sender may await that result, or simply check if the processing is successful.
		* They may also close the future if the result is not longer needed, or ignore it - but in that case it's better to use
		* the "!" operator instead.
		*
		* @param msg the message to send to the actor.
		* @return a `CloseableFuture` containing the response from the actor.
		*/
	def ask(msg: into[Msg], actorPath: ActorPath): CloseableFuture[Msg]
	inline def ask(msg: into[Msg]): CloseableFuture[Msg] = ask(msg, ActorPath.Direct)
	inline def ?(msg: into[Msg]): CloseableFuture[Msg] = ask(msg)

	/**
		* Sends a system message to the actor.
		*
		* System messages are defined in [[SystemMsg]]. They are processed asynchronously, just like regular messages
		* but they are not affected by the actor being paused (since  a system message might be used to unpause or close
		* a paused actor). No response will be returned to the sender.
		*
		* @param msg the message to send to the actor.
		*/
	def tell(msg: SystemMsg, actorPath: ActorPath): Unit
	inline def tell(msg: SystemMsg): Unit = tell(msg, ActorPath.Direct)
	inline def !(msg: SystemMsg): Unit = tell(msg)

	/**
		* Sends a message to the actor without expecting a response.
		*
		* This method is used to asynchronously send a message to the actor.
		* The message will be processed according to the actor's behavior,
		* but no response will be returned to the sender. This is useful
		* for fire-and-forget scenarios where the sender does not need to
		* track the result of the message processing.
		*
		* @param msg The message to be sent to the actor.
		*/
	def tell(msg: into[Msg], actorPath: ActorPath): Unit
	inline def tell(msg: into[Msg]): Unit = tell(msg, ActorPath.Direct)
	inline def !(msg: into[Msg]): Unit = tell(msg)

	/** `inform` is a posh version of `tell` that allows for sending messages of a different type than
		* the main [[Msg]] type of the given system. It comes with some additional steps, so if you don't need it,
		* stick to `tell`, either directly, or by providing a conversion between your message type and [[Msg]].
		* 
		* `inform` sends a wrapped regular message to `actorPath` (this actor by default), without a reply.
	  * Use the destination's declared protocol for `M`, including the root type for a hierarchy.
	  * No conversion is applied. A receiver that rejects the protocol logs the mismatch.
		* */
	inline def inform[M : ClassTag](msg: M, actorPath: ActorPath = Direct): Unit = tell(SystemMsg.wrap(msg), actorPath)
	inline def !*[M : ClassTag](t: (M, ActorPath)): Unit = inform(t._1, t._2)
	inline def !*[M : ClassTag](msg: M): Unit = inform(msg)
	
	/**`inquire` is a posh version of `ask` that allows for sending messages of a different type than
		* the main [[Msg]] type of the given system. It comes with some additional steps, so if you don't need it,
		* stick to `ask`, either directly, or by providing a conversion between your message type and [[Msg]].
		* 
		*  `inquire` sks `actorPath` (this actor by default) using the destination's declared protocol `M`.
	  * Specify the root type when sending a case of a hierarchy. Returns the unwrapped reply as `M`;
	  * a protocol mismatch or malformed reply fails the future with `UnhandledMsgException`.
	  * An ask still pending when the receiver shuts down is not guaranteed to complete. */
	def inquire[M: ClassTag](msg: M, actorPath: ActorPath = Direct)(using ExecutionContext): CloseableFuture[M] =
		ask(SystemMsg.wrap(msg), actorPath).flatMap {
			case w: WrappedMsg[?] if w.msgTag == summon[ClassTag[M]] => CloseableFuture.successful(w.msg.asInstanceOf[M])
			case other                                               => unhandledMsg[M](other.toString)
		}
	inline def ?*[M: ClassTag](t: (M, ActorPath))(using ExecutionContext): CloseableFuture[M] = inquire(t._1, t._2)
	inline def ?*[M: ClassTag](msg: M)(using ExecutionContext): CloseableFuture[M] = inquire(msg)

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
		*/
	inline def log(msg: LogMsg): Unit = if (!isClosed) system.foreach { _ ! WrappedMsg(msg, tags = Set(ActorTag.Log)) }

	/** Sends an error-level log message to the log actor of this actor's system; see [[log]].
		*
		* @param str the text of the message
		*/
	inline def logError(str: String): Unit = log(LogMsg.Error(str))

	/** Sends a warn-level log message to the log actor of this actor's system; see [[log]].
		*
		* @param str the text of the message
		*/
	inline def logWarn(str: String): Unit = log(LogMsg.Warn(str))

	/** Sends an info-level log message to the log actor of this actor's system; see [[log]].
		*
		* @param str the text of the message
		*/
	inline def logInfo(str: String): Unit = log(LogMsg.Info(str))

	/** Sends a debug-level log message to the log actor of this actor's system; see [[log]].
		*
		* @param str the text of the message
		*/
	inline def logDebug(str: String): Unit = log(LogMsg.Debug(str))


	/**
		* Retrieves the current state of the actor
		* @return the current state
		*/
	def state: State
	
	/**
		* Returns whether the actor works on a serial dispatch queue.
		*/
	val isSerial: Boolean

	/**
		* Returns this actor's parent, if any. Its regular message protocol may differ from this actor's.
		*/
	def parent: Option[ActorRef[?]]

	/**
		* Returns this actor's system, if any. Its regular message protocol may differ from this actor's.
		*/
	def system: Option[ActorSystem[?]]
	
	val tags: Set[ActorTag] = Set.empty
}

object Actor {
	@static private val noResponse: Failure[Nothing] = Failure[Nothing](new IllegalStateException("No response"))
	@static private val ignored: Success[Option[Nothing]] = Success[Option[Nothing]](None)
	@static private[actors] val actorIsClosed = IllegalStateException("Actor is closed")
	@static private[actors] val actorIsInit = IllegalStateException("Actor is already initialized")
	@static val DoNothing: MutableActor[?, ?] => Unit = _ => ()
	
	/**
		* A special type of a failure indicating that although the message was received via the "?" (ask) operator and it was
		* processed, no response was given as the result.
		*
		* @return A `Failure` instance wrapping an `IllegalStateException`: "no response".
		*/
	inline def FailToRespond[Msg]: Failure[Msg] = noResponse.asInstanceOf[Failure[Msg]]

	/**
		* A special type of response, indicating the incoming message was ignored. It's not necessarily an error.
		* @return A `Success` instance wrapping `None`
		*/
	inline def NoResponse[Msg]: Success[Option[Msg]] = ignored.asInstanceOf[Success[Option[Msg]]]

	/**
		* A special type of failure indicating that the actor is closed and cannot process any more messages.
		*/
	inline def ActorIsClosed[Msg](using ExecutionContext): CloseableFuture[Msg] = CloseableFuture.failed[Msg](actorIsClosed)

	/**
		* A special type of failure indicating that the actor is already initialized and cannot process certain messages.
		*/
	inline def ActorIsInit[Msg](using ExecutionContext): CloseableFuture[Msg] = CloseableFuture.failed[Msg](actorIsInit)

	/**
		* A special type of failure indicating that the actor could not be closed because one of its
		* `onClose` behaviors threw an exception. The actor stays open and the close can be retried.
		*/
	final case class CloseFailedException(actorId: ActorId) extends IllegalStateException(s"Failed to close actor $actorId")

	/**
		* A special type of failure indicating that the actor ID is invalid
		*/
	final case class InvalidIdException(id: ActorId | BehId | TBehId | PBehId | FailId) extends IllegalArgumentException(s"Invalid id: $id")
	
	/**
		* A special type of response, indicating that an invalid actor ID was provided.
		* @return a failed `CloseableFuture` with an `InvalidIdException`.
		*/
	inline def invalidId[Msg](id: ActorId | BehId | TBehId | PBehId | FailId)(using ExecutionContext): CloseableFuture[Msg] =
		CloseableFuture.failed(InvalidIdException(id))

	/**
		* A special type of failure indicating that the actor ID is invalid
		*/
	final case class InvalidStateException[State](actorId: ActorId, state: Option[State]) 
		extends IllegalStateException(s"Actor $actorId, invalid state: $state")

	/**
		* A special type of response, indicating that the actor entered an invalid state or no state / invalid state was 
		* assigned to it.
		*
		* @return a failed `CloseableFuture` with an `InvalidStateException`.
		*/
	inline def invalidState[Msg, State](actorId: ActorId, state: Option[State])(using ExecutionContext): CloseableFuture[Msg] =
		CloseableFuture.failed(InvalidStateException(actorId, state))
	
	/**
		* A special type of failure indicating that an unhandled message was received.
		*/
	final case class UnhandledMsgException(msg: String) extends IllegalArgumentException(s"Unhandled message: $msg")

	/**
		* A special type of response, indicating that the received messages was not handled (probably not recognized).
		* * @return a failed `CloseableFuture` with an `UnhandledMsgException`.
		*/
	inline def unhandledMsg[Msg](error: String)(using ExecutionContext): CloseableFuture[Msg] =
		CloseableFuture.failed(UnhandledMsgException(error))

	/**
		* A special type of failure indicating that an invalid path.
		*/
	final case class WrongPathException(path: ActorPath) extends IllegalArgumentException(s"Wrong path: $path")

	/**
		* A special type of response, indicating that the provided actor path is invalid.
		* * @return a failed `CloseableFuture` with an `WrongPathException`.
		*/
	inline def wrongPath[Msg](path: ActorPath)(using ExecutionContext): CloseableFuture[Msg] =
		CloseableFuture.failed(WrongPathException(path))

	final case class NoRefFound(tags: Set[ActorTag]) extends IllegalArgumentException(s"No ref found for tags: ${tags.map(_.name).mkString(",")}")
	
	inline def noRefFound(tags: Set[ActorTag])(using ExecutionContext): CloseableFuture[SystemMsg] =
		CloseableFuture.failed(NoRefFound(tags))
	
	/**
		* Default heartbeat strategy for the actor.
		*
		* By default, the strategy is set to `HeartBeatStrategy.Linear` with a heartbeat interval of 100 milliseconds.
		*
		* @see [[HeartBeatStrategy]]
		*/
	val defBeat: HeartBeatStrategy = HeartBeatStrategy.Linear(100L.millis)

	/**
		* Creates a new actor instance with the given initial state, behavior, and heartbeat strategy.
		* The actor is initialized immediately after creation. It's going to use the `ExecutionContext` passed to it
		* as an implicit parameter.
		*
		* Use only when you want a single independent actor.
		* For a bigger system, use [[ActorSystem]] and/or [[ActorBuilder]].
		*
		* @param state    The initial state of the actor.
		* @param pf The behavior of the actor, responsible for handling incoming messages.
		* @param beat     The heartbeat strategy used to configure the actor's responsiveness.
		* @return An initialized actor instance.
		*/
	def apply[Msg : ClassTag, State : ClassTag](state: State, pf: PF[Msg, State], beat: HeartBeatStrategy)
	                          (using ExecutionContext): Actor[Msg, State] =
		new ActorImpl[Msg, State](ActorId(), state, beat).tap { actor =>
			actor.setBehavior(Behaviors.registerPF(pf))
			actor.initialize()
		}

	/**
		* Creates a actor with the specified initial state, behavior, and heartbeat strategy.
		* The new actor runs on a serial dispatch queue.
		*
		* Use only when you want a single independent actor.
		* For a bigger system, use [[ActorSystem]] and/or [[ActorBuilder]].
		*
		* @param state    The initial state of the actor.
		* @param pf       The behavior of the actor, responsible for handling incoming messages.
		* @param beat     The heartbeat strategy used to configure the actor's responsiveness.
		* @return An initialized serial actor instance.
		*/
	inline def serial[Msg : ClassTag, State : ClassTag](state: State, pf: PF[Msg, State], beat: HeartBeatStrategy): Actor[Msg, State] = {
		given ec: ExecutionContext = DispatchQueue(DispatchQueue.Serial, ExecutionContext.global)
		apply(state, pf, beat)
	}

	/**
		* Creates a actor with the specified behavior and heartbeat strategy.
		* The actor is initialized immediately after creation. It's going to use the `ExecutionContext` passed to it
		* as an implicit parameter.
		*
		* Use only when you want a single independent actor.
		* For a bigger system, use [[ActorSystem]] and/or [[ActorBuilder]].
		*
		* @param pf       The behavior of the actor, responsible for handling incoming messages.
		* @param beat     The heartbeat strategy used to configure the actor's responsiveness.
		* @return An initialized serial actor instance.
		*/
	inline def apply[Msg : ClassTag](pf: PF[Msg, Unit], beat: HeartBeatStrategy)(using ExecutionContext): Actor[Msg, Unit] =
		apply((), pf, beat)

	/**
		* Creates a actor with the specified behavior and heartbeat strategy.
		* The new actor runs on a serial dispatch queue.
		*
		* Use only when you want a single independent actor.
		* For a bigger system, use [[ActorSystem]] and/or [[ActorBuilder]].
		*
		* @param pf       The behavior of the actor, responsible for handling incoming messages.
		* @param beat     The heartbeat strategy used to configure the actor's responsiveness.
		* @return An initialized serial actor instance.
		*/
	inline def serial[Msg : ClassTag](pf: PF[Msg, Unit], beat: HeartBeatStrategy): Actor[Msg, Unit] =
		serial((), pf, beat)


	/**
		* Creates a actor with the specified behavior.
		* The actor is initialized immediately after creation. It's going to use the `ExecutionContext` passed to it
		* as an implicit parameter.
		*
		* Use only when you want a single independent actor.
		* For a bigger system, use [[ActorSystem]] and/or [[ActorBuilder]].
		*
		* @param pf The behavior of the actor, responsible for handling incoming messages.
		* @return An initialized serial actor instance.
		*/
	inline def apply[Msg : ClassTag](pf: PF[Msg, Unit])(using ExecutionContext): Actor[Msg, Unit] =
		apply((), pf, defBeat)


	/**
		* Creates a actor with the specified behavior.
		* The new actor runs on a serial dispatch queue.
		*
		* Use only when you want a single independent actor.
		* For a bigger system, use [[ActorSystem]] and/or [[ActorBuilder]].
		*
		* @param pf The behavior of the actor, responsible for handling incoming messages.
		* @return An initialized serial actor instance.
		*/
	inline def serial[Msg : ClassTag](pf: PF[Msg, Unit]): Actor[Msg, Unit] = serial((), pf, defBeat)
}
