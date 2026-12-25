package io.github.makingthematrix.signals3.actors

import io.github.makingthematrix.signals3.{BehId, PBehId, TBehId}

import scala.annotation.static
import scala.concurrent.ExecutionContext
import scala.reflect.{ClassTag, TypeTest}

/**
	* Represents system-level messages that can be used to control or affect the behavior
	* of an actor. These messages are typically utilized for lifecycle management or operational changes within a system.
	*
	* The `SystemMsg` enum contains the following members:
	* - `Pause`: the actor should temporarily suspend operations.
	* - `Unpause`: the actor should resume operations after being paused.
	* - `Close`: the actor should terminate its operations.
	* - `Done`: a response message confirming that the operation was successful.
	* - `InvalidId`: a response message indicating that the provided behavior ID is invalid, usually combined with `CloseableFuture.failed`
	* - `SetBehavior(pbehId)` - pushes the partial behavior registered under this id onto the actor's behavior stack,
	*   making it the current behavior; setting the current behavior again is a no-op
	* - `UnwindBehavior` - pops the actor's behavior stack, so the previously set behavior becomes current again;
	*   unwinding below the last behavior is a silent no-op
	* - `AddOnBeat(tbehId)` - adds the total behavior registered under this id to the actor's heartbeat
	* - `RemoveOnBeat(tbehId)` - removes the heartbeat behavior with this id from the actor, if attached
	* - `ResetOnBeat` - removes all the actor's heartbeat behaviors
	* - `AddOnInit(behId)` - adds the behavior registered under this id to the actor's init event -
	*   as init runs once, it only fires if the actor has not been initialized yet;
	*   `AddOnPause(behId)`, `AddOnUnpause(behId)`, `AddOnClose(behId)` do the same for the other
	*   lifecycle events
	* - `RemoveOnInit(behId)`, `RemoveOnPause(behId)`, `RemoveOnUnpause(behId)`, `RemoveOnClose(behId)` -
	*   remove the id from the given event's registry, if attached; an id which was never attached
	*   is silently ignored
	* - `ResetOnInit`, `ResetOnPause`, `ResetOnUnpause`, `ResetOnClose` - detach all the ids of the
	*   given lifecycle event; the functions stay registered in the `Behaviors` library
	* - `Spawn(...)` - spawn a child with the parent's protocol and current state. Options include its id,
	*   behavior, heartbeat, and the ids of the behaviors for all five lifecycle events
	*   (`onInit`, `onBeat`, `onPause`, `onUnpause`, `onClose`).
	* - `ActorClosed(actorId)` - informs that another actor has closed
	* - `Register(ref, tags, asChild)` - register the reference and its declared protocol in the system,
	*   optionally as a child. Its protocol need not match the system's (see Message types in [[Actor]]).
	* - `RegisterAsChild(ref, tags)` - register a direct child with its own declared protocol.
	* - `Unregister(actorId)` - used to unregister an actor from the system or another actor dictionary
	* - `AskForRef(actorId, systemId)` - asks for another actor's reference and expects the response to come through `ask`
	* - `AskForRefAsync(sender, actorId, systemId)` - asks for another actor's reference and expects the response to come as a separate message
	* - `Ref(ref)` - a lookup or registration reply carrying a reference and its declared protocol.
	*   Use `as[M]` for repeated typed sends; for a hierarchy, request the root declared by the actor.
	* - `Requeue(actorId, msg, tryNumber)` - retries a local send with the declared tag. When constructing
	*   one explicitly, use `Requeue[Protocol](...)`, not the inferred type of a single case. An ask
	*   returns `Done` when forwarded, not when processed by the receiving actor.
	* - `WrappedMsg` - carries a regular message through system routes without conversion. The receiver
	*   checks the protocol and wraps successful ask replies; use `inform`/`inquire` for this path.
	*/
enum SystemMsg {
	case Pause, Unpause, Close, Done, InvalidId, InvalidState
	case SetBehavior(pbehId: PBehId)
	case UnwindBehavior
	case AddOnBeat(tbehId: TBehId)
	case AddOnInit(behId: BehId | TBehId)
	case AddOnPause(behId: BehId | TBehId)
	case AddOnUnpause(behId: BehId | TBehId)
	case AddOnClose(behId: BehId | TBehId)
	case RemoveOnBeat(tbehId: TBehId)
	case RemoveOnInit(behId: BehId | TBehId)
	case RemoveOnPause(behId: BehId | TBehId)
	case RemoveOnUnpause(behId: BehId | TBehId)
	case RemoveOnClose(behId: BehId | TBehId)
	case ResetOnBeat
	case ResetOnInit
	case ResetOnPause
	case ResetOnUnpause
	case ResetOnClose
	case Spawn(actorId: ActorId = ActorId.Empty,
	           behavior: PBehId = PBehId.Empty,
	           heartbeat: Option[HeartBeatStrategy] = None,
	           onInit: Set[BehId | TBehId] = Set.empty,
	           onBeat: Set[TBehId] = Set.empty,
	           onPause: Set[BehId] = Set.empty,
	           onUnpause: Set[BehId] = Set.empty,
	           onClose: Set[BehId] = Set.empty,
	           tags: Set[ActorTag] = Set.empty,
	           initialize: Boolean = true,
	           useSerialDispatch: Boolean = false,
	           executionContext: Option[ExecutionContext] = None)
	case ActorClosed(actorId: ActorId)
	case Register[Msg](ref: ActorRef[Msg], tags: Set[ActorTag] = Set.empty, asChild: Boolean = false)(using val msgTag: ClassTag[Msg])
	case RegisterAsChild[Msg](ref: ActorRef[Msg], tags: Set[ActorTag] = Set.empty)(using val msgTag: ClassTag[Msg])
	case Unregister(actorId: ActorId)
	case AskForRef(actorId: ActorId = ActorId.Empty, systemId: ActorId = ActorId.Empty, tags: Set[ActorTag] = Set.empty)
	case AskForChild[Msg](actorId: ActorId)(using val msgTag: ClassTag[Msg])
	case AskForRefAsync[Msg](sender: Actor[Msg, ?], actorId: ActorId = ActorId.Empty, systemId: ActorId = ActorId.Empty, tags: Set[ActorTag] = Set.empty)
	case Ref[Msg](ref: ActorRef[Msg])(using val msgTag: ClassTag[Msg])
	case Requeue[Msg](actorId: ActorId, msg: Msg, tryNumber: Int = 0)(using val msgTag: ClassTag[Msg])
	case SysRequeue(actorId: ActorId, msg: SystemMsg, tryNumber: Int = 0)
	case RegisterSystem[Msg](system: RemoteSystem[Msg], tags: Set[ActorTag] = Set.empty)
	case SystemClosed(systemId: ActorId)
	case UnregisterSystem(systemId: ActorId)
	case AskForSystem(systemId: ActorId = ActorId.Empty, tags: Set[ActorTag] = Set.empty)
	case AskForSystemAsync[Msg](sender: Actor[Msg, ?], systemId: ActorId = ActorId.Empty, tags: Set[ActorTag] = Set.empty)
	case RemoteRef[Msg](ref: RemoteSystem[Msg])
	/** Carries a regular message through system-message routing without converting it. The receiver
	  * enqueues the payload only if its declared message tag matches `msgTag` exactly. A successful
	  * ask returns the behavior's reply in another `WrappedMsg` with the same protocol tag. Specify
	  * the receiver's protocol when wrapping a subtype: `WrappedMsg[Shape](Circle(1))`. */
	case WrappedMsg[Msg](msg: Msg, tags: Set[ActorTag] = Set.empty)(using val msgTag: ClassTag[Msg])
}

object SystemMsg {
	inline def register[Msg : ClassTag](actor: Actor[Msg, ?], tags: Set[ActorTag] = Set.empty, asChild: Boolean = false): Register[Msg] =
		Register(LocalActorRef(actor), tags, asChild)

	inline def registerAsChild[Msg: ClassTag](actor: Actor[Msg, ?], tags: Set[ActorTag] = Set.empty): RegisterAsChild[Msg] =
		RegisterAsChild(LocalActorRef(actor), tags)

	inline def ref[Msg : ClassTag](actorRef: ActorRef[Msg]): Ref[Msg] = Ref(actorRef)
	inline def ref[Msg : ClassTag](actor: Actor[Msg, ?]): Ref[Msg] = ref(LocalActorRef(actor))

	inline def wrap[Msg : ClassTag](msg: Msg): WrappedMsg[Msg] = WrappedMsg(msg)

	inline def askForChild[Msg : ClassTag](actorId: ActorId): AskForChild[Msg] = AskForChild[Msg](actorId)

	extension (r: Ref[?]) {
		/** Returns the reference only if the declared message tags are equal, not merely assignable.
		  * Request the actor's declared `Msg`, the root for a hierarchy. A `ClassTag` does not
		  * distinguish erased type arguments. */
		def as[M](using tag: ClassTag[M]): Option[ActorRef[M]] =
			if (r.msgTag == tag)
				Some(r.ref.asInstanceOf[ActorRef[M]])
			else
				None
	}

	/**
		* Creates a "trusted" [[scala.reflect.TypeTest]] used to match on `SystemMsg` cases with type parameters
		* without giving up the full static type of the matched message.
		*
		* The type arguments of such cases are erased at runtime, so a plain type pattern like
		* `case msg: RegisterSystem[Msg]` cannot be checked - the compiler emits an unchecked warning
		* and falls back to testing only the runtime class of the message. A `TypeTest` created by this method
		* does exactly that check, but in one auditable place: it verifies the runtime class of the scrutinee
		* and then casts the message to the full type, taking the type arguments on trust. Only `ActorSystem`'s `RegisterSystem` handler relies on this:
		* a peer (or its conversion bridge) must expose the local system's message type.
		*
		* @tparam S the supertype of the matched values - in practice `SystemMsg`
		* @tparam T the expected subtype of the matched values, e.g. `SystemMsg.RegisterSystem[Msg]`
		* @return a `TypeTest[S, T]` which matches any value of the runtime class of `T`
		*/
	
	@static private[actors] final class SystemMsgTypeTest[S, T](using ct: ClassTag[T]) extends TypeTest[S, T] {
		override inline def unapply(s: S): Option[s.type & T] =
			if (ct.runtimeClass.isInstance(s)) Some(s.asInstanceOf[s.type & T]) else None
	}
		
	private[actors] inline def trusted[S, T](using ClassTag[T]): TypeTest[S, T] = new SystemMsgTypeTest[S, T]
}
