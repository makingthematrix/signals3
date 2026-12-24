package io.github.makingthematrix.signals3.actors

import io.github.makingthematrix.signals3.actors.Actor
import scala.annotation.unused
import scala.concurrent.ExecutionContext
import scala.util.{Success, Try}

/**
	* Converts a value of type `T` to a string and back, for persistence.
	*
	* The user provides implementations for their message (`Msg`) and state (`State`) types.
	* The library uses these to turn actor data into the string-only [[ActorData]] form and back.
	* Implementations should be deterministic: serializing the same value twice must produce
	* the same string, and `deserialize(serialize(t))` must equal `t`.
	*
	* @tparam T the type to serialize
	*/
trait Serializer[T] {
	/** Serializes a value to its string form. */
	def serialize(t: T): String
	/** Deserializes a string back to a value. Throws if the string is malformed. */
	def deserialize(s: String): T
}

/**
	* A serializable snapshot of an actor's state, used by [[Persist]] to store and recover actors.
	*
	* All fields are strings or collections of strings — no `Option`, no generics, no custom types.
	* Empty string signifies the absence of a value (consistent with `ActorId.Empty` elsewhere
	* in the codebase). This keeps the snapshot serializable by any JSON library without
	* custom serializers for the framework types.
	*
	* @param version schema version for future evolution; currently always `1` and unused
	* @param id the actor's id
	* @param state the internal state, serialized via `Serializer[State]`
	* @param behaviorStack the behavior stack ids (top-first), as `PBehId` strings
	* @param onInit ids of the `onInit` lifecycle behaviors
	* @param onPause ids of the `onPause` lifecycle behaviors
	* @param onUnpause ids of the `onUnpause` lifecycle behaviors
	* @param onClose ids of the `onClose` lifecycle behaviors
	* @param onBeat ids of the `onBeat` lifecycle behaviors
	* @param heartbeatId the persistence id of the heartbeat strategy (see [[HeartBeatStrategy]]);
	*                    empty if none
	* @param children ids of the child actors; empty if none. Children are not persisted
	*                 recursively — each child persists itself.
	* @param parent the parent actor's id; empty if none
	* @param system the actor system's id; empty if none
	* @param tags the actor's tag names
	* @param messages the pending regular messages, serialized via `Serializer[Msg]`;
	*                 pending ask promises are dropped
	*/
final case class ActorData(
	@unused version: Int = 1,
	id: String,
	state: String,
	behaviorStack: List[String],
	onInit: Set[String],
	onPause: Set[String],
	onUnpause: Set[String],
	onClose: Set[String],
	onBeat: Set[String],
	heartbeatId: HeartBeatId,
	children: Set[String],
	parent: String,
	system: String,
	tags: Set[String],
	messages: List[String]
)

/**
	* The user-provided persistence backend. The library calls [[persist]] to store a snapshot
	* and [[recover]] to load one. Implementations typically write to a file, a database,
	* or any other storage — the library does not prescribe the medium.
	*
	* Both methods return `Try` — errors are explicit values, not thrown exceptions (per the
	* project coding standard). Implementations should catch their own exceptions and return
	* them as `Failure`.
	*/
trait Persist {
	/** Stores a snapshot of an actor. */
	def persist(data: ActorData): Try[Unit]
	/** Loads the snapshot for the given actor id, or `None` if none exists. */
	def recover(actorId: String): Try[Option[ActorData]]
}

/**
	* The singleton entry point for persistence, following the [[io.github.makingthematrix.signals3.Logger]]
	* pattern. Holds the user-provided [[Persist]] instance; defaults to a no-op so the library
	* works without persistence configured.
	*
	* [[persist]] and [[recover]] are the on-demand triggers. The on-close trigger is wired
	* inside `BaseActor.shutdown()` (Phase 3).
	*/
object Persistence {
	/** The default no-op backend: `persist` succeeds immediately, `recover` finds nothing. */
	private val noOpPersist: Persist = new Persist {
		def persist(data: ActorData): Try[Unit] = Success(())
		def recover(actorId: String): Try[Option[ActorData]] = Success(None)
	}

	@volatile private var instance: Persist = noOpPersist

	/** Sets the persistence backend. */
	inline def set(persist: Persist): Unit = { instance = persist }

	/** Returns the current persistence backend. */
	inline def apply(): Persist = instance

	/** Resets the backend to the no-op default. For tests. */
	inline def reset(): Unit = { instance = noOpPersist }

	/**
		* Persists a snapshot of the given actor using the current [[Persist]] backend.
		*
		* Implemented in Phase 2 — requires `toActorData` on `BaseActor`.
		*/
	def persist[Msg, State](actor: Actor[Msg, State])(using Serializer[Msg], Serializer[State]): Try[Unit] = ???

	/**
		* Recovers an actor from its persisted snapshot using the current [[Persist]] backend.
		*
		* Implemented in Phase 4 — requires the full recovery process.
		*/
	def recover[Msg, State](actorId: String)(using Serializer[Msg], Serializer[State], ExecutionContext): Try[Option[Actor[Msg, State]]] = ???
}
