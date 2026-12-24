package io.github.makingthematrix.signals3.actors

import io.github.makingthematrix.signals3.{BehId, FailId, PBehId, TBehId}

import scala.annotation.unused
import scala.concurrent.ExecutionContext
import scala.util.{Success, Try}

/**
	* Converts a value of type `T` to a string and back, for persistence.
	*
	* Default instances are provided for common types (`Unit`, `Int`, `Double`, `Float`,
	* `Boolean`, `String`). For other types, the user provides an implementation or uses
	* [[Serializer.noSerializer]] when persistence is not needed for that type.
	* Implementations should be deterministic: serializing the same value twice must produce
	* the same string, and `deserialize(serialize(t))` must equal `Some(t)`.
	*
	* @tparam T the type to serialize
	*/
trait Serializer[T] {
	/** Serializes a value to its string form. */
	def serialize(t: T): String
	/** Deserializes a string back to a value. `None` if the string is malformed. */
	def deserialize(s: String): Option[T]
}

/** Default [[Serializer]] instances for common types and the [[noSerializer]] escape hatch. */
object Serializer {
	/** A non-functioning serializer: `serialize` returns `""`, `deserialize` returns `None`.
	  * Use when a type does not need to be persisted. */
	def noSerializer[T]: Serializer[T] = new Serializer[T] {
		override def serialize(t: T): String = ""
		override def deserialize(s: String): Option[T] = None
	}
	
	given Serializer[Unit] = new Serializer[Unit] {
		override def serialize(t: Unit): String = ""
		override def deserialize(s: String): Option[Unit] = Some(())
	}

	given Serializer[Int] = new Serializer[Int] {
		override def serialize(t: Int): String = t.toString
		override def deserialize(s: String): Option[Int] = s.toIntOption
	}

	given Serializer[Double] = new Serializer[Double] {
		override def serialize(t: Double): String = t.toString
		override def deserialize(s: String): Option[Double] = s.toDoubleOption
	}

	given Serializer[Float] = new Serializer[Float]{
		override def serialize(t: Float): String = t.toString
		override def deserialize(s: String): Option[Float] = s.toFloatOption
	}

	given Serializer[Boolean] = new Serializer[Boolean] {
		override def serialize(t: Boolean): String = t.toString
		override def deserialize(s: String): Option[Boolean] = s.toBooleanOption
	}

	given Serializer[String] = new Serializer[String] {
		override def serialize(t: String): String = t
		override def deserialize(s: String): Option[String] = Some(s)
	}
}

/**
	* A serializable snapshot of an actor's state, used by [[Persist]] to store and recover actors.
	*
	* Id fields use their opaque types (`ActorId`, `PBehId`, `BehId | TBehId`, `FailId`,
	* `HeartBeatId`) — all `String` at runtime, so JSON serialization works without custom
	* serializers. Use `.str` on any id to get its string form. `state`, `tags`, and `messages`
	* are plain strings (serialized user data). An empty id (e.g. `ActorId.Empty`) signifies
	* the absence of a value.
	*
	* @param version schema version for future evolution; currently always `1` and unused
	* @param id the actor's id
	* @param state the internal state, serialized via `Serializer[State]`
	* @param behaviorStack the behavior stack ids (top-first)
	* @param onInit ids of the `onInit` lifecycle behaviors
	* @param onInitFailed ids of the `onInitFailed` failure behaviors
	* @param onPause ids of the `onPause` lifecycle behaviors
	* @param onPauseFailed ids of the `onPauseFailed` failure behaviors
	* @param onUnpause ids of the `onUnpause` lifecycle behaviors
	* @param onUnpauseFailed ids of the `onUnpauseFailed` failure behaviors
	* @param onClose ids of the `onClose` lifecycle behaviors
	* @param onCloseFailed ids of the `onCloseFailed` failure behaviors
	* @param onBeat ids of the `onBeat` lifecycle behaviors
	* @param onBeatFailed ids of the `onBeatFailed` failure behaviors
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
	id: ActorId,
	state: String,
	behaviorStack: List[PBehId],
	onInit: Set[BehId | TBehId],
	onInitFailed: Set[FailId],
	onPause: Set[BehId | TBehId],
	onPauseFailed: Set[FailId],
	onUnpause: Set[BehId | TBehId],
	onUnpauseFailed: Set[FailId],
	onClose: Set[BehId | TBehId],
	onCloseFailed: Set[FailId],
	onBeat: Set[BehId | TBehId],
	onBeatFailed: Set[FailId],
	heartbeatId: HeartBeatId,
	children: Set[ActorId],
	parent: ActorId,
	system: ActorId,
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
	def recover(actorId: ActorId): Try[Option[ActorData]]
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
		def recover(actorId: ActorId): Try[Option[ActorData]] = Success(None)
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
		* Extracts the actor's data via `toActorData`, then stores it. A failure in
		* either step is returned as a `Failure`.
		*/
	def persist[Msg, State](actor: Actor[Msg, State]): Try[Unit] = actor.toActorData.flatMap(instance.persist)

	/**
		* Recovers an actor from its persisted snapshot using the current [[Persist]] backend.
		*
		* Implemented in Phase 4 — requires the full recovery process.
		*/
	def recover[Msg : Serializer, State : Serializer](actorId: ActorId)(using ExecutionContext): Try[Option[Actor[Msg, State]]] = ???
}
