package io.github.makingthematrix.signals3.actors

import io.github.makingthematrix.signals3.{BehId, Behaviors, Closeable, FailId, Logger, Pausable, PBehId, TBehId}

import scala.concurrent.ExecutionContext
import scala.reflect.ClassTag
import scala.util.{Failure, Success, Try}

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
	* @param version schema version for future evolution; the only supported version is
	*               [[ActorData.CurrentVersion]] — recovery fails on any other
	*               (see [[Persistence.ValidationException]])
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
	version: Int = ActorData.CurrentVersion,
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
	onBeat: Set[TBehId],
	onBeatFailed: Set[FailId],
	heartbeatId: HeartBeatId,
	children: Set[ActorId],
	parent: ActorId,
	system: ActorId,
	tags: Set[String],
	messages: List[String]
)

/** Companion of [[ActorData]] — holds the schema version constant. */
object ActorData {
	/** The schema version this library writes and accepts on recovery. */
	final val CurrentVersion: Int = 1
}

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
	def recover(actorId: ActorId): Try[ActorData]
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
	/** The default no-op backend: `persist` succeeds immediately, `recover` fails with
	  * [[Actor.InvalidIdException]] (no data is ever stored). */
	private val noOpPersist: Persist = new Persist {
		def persist(data: ActorData): Try[Unit] = Success(())
		def recover(actorId: ActorId): Try[ActorData] = Failure(Actor.InvalidIdException(actorId))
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
		* The recovery process:
		* 1. Fetches [[ActorData]] from the backend. Not found → `Failure(InvalidIdException)`.
		* 2. Validates the data: an id mismatch with the requested actor or an unsupported
		*    schema version → `Failure(ValidationException)`.
		* 3. Deserializes the state. Malformed data → `Failure(DeserializationException)`.
		* 4. Rebuilds the actor via [[ActorBuilder]] with id, heartbeat, tags, and lifecycle behaviors.
		* 5. Rebuilds the behavior stack (persisted top-first, pushed bottom-first).
		* 6. Enqueues deserialized pending messages.
		* 7. Initializes the actor.
		*
		* Parent, system, and children are logged but not re-linked — that is a v2 feature.
		* Unregistered behavior ids and unknown tags are skipped with a warning.
		* Temporary lifecycle ids are excluded from snapshots (their closures capture the original actor).
		*/
	def recover[Msg : {ClassTag, Serializer}, State : {ClassTag, Serializer}]
						 (actorId: ActorId)(using ExecutionContext): Try[Actor[Msg, State] & Closeable & Pausable] =
		instance.recover(actorId).flatMap { data =>
			validate(actorId, data) match {
				case Some(error) => Failure(error)
				case None        => recoverFromData(data)
			}
		}

	/** The failure returned when persisted data cannot be deserialized. */
	final case class DeserializationException(actorId: ActorId, field: String)
		extends IllegalStateException(s"Cannot deserialize $field for actor $actorId")

	/** The failure returned when persisted data fails validation: the data's id does not match
	  * the requested actor id, or its schema version is not supported. */
	final case class ValidationException(actorId: ActorId, reason: String)
		extends IllegalStateException(s"Invalid persisted data for actor $actorId: $reason")

	/** Validates the backend's data before recovery touches it: an id mismatch means the
	  * backend returned another actor's snapshot, and an unsupported version would be
	  * silently misinterpreted. Returns the failure to return, or `None` if the data is valid. */
	private def validate(requestedId: ActorId, data: ActorData): Option[ValidationException] =
		if (data.id != requestedId)
			Some(ValidationException(requestedId, s"id mismatch: the backend returned data for ${data.id.str}"))
		else if (data.version != ActorData.CurrentVersion)
			Some(ValidationException(requestedId, s"unsupported schema version ${data.version} (supported: ${ActorData.CurrentVersion})"))
		else None

	private def recoverFromData[Msg : {ClassTag, Serializer}, State : {ClassTag, Serializer}]
	                           (data: ActorData)(using ExecutionContext): Try[Actor[Msg, State] & Closeable & Pausable] = {
		val sm = summon[Serializer[Msg]]
		val ss = summon[Serializer[State]]

		ss.deserialize(data.state) match {
			case None => Failure(DeserializationException(data.id, "state"))
			case Some(state) => Try {
				// Resolve tags — unknown (user-defined) tags are skipped with a warning.
				val tags = data.tags.flatMap(ActorTag.tagFromName)
				val unknownTags = data.tags -- tags.map(_.name)
				if (unknownTags.nonEmpty)
					Logger.warn(data.id.str, s"Unknown tags skipped during recovery: $unknownTags")

				// Build the actor with lifecycle behaviors. The builder filters
				// unregistered ids and logs them. onPause/onUnpause/onClose accept
				// BehId | TBehId directly. onBeat accepts only TBehId by design
				// (see MutableActor.onBeat Scaladoc); ActorData.onBeat is already
				// Set[TBehId], so no cast is needed.
				val actor = ActorBuilder[Msg, State](state)
					.withId(data.id)
					.withHeartbeatId(data.heartbeatId)
					.withTags(tags)
					.addOnInits(data.onInit)
					.addOnInitFailedIds(data.onInitFailed)
					.addOnPauses(data.onPause)
					.addOnPauseFailedIds(data.onPauseFailed)
					.addOnUnpauses(data.onUnpause)
					.addOnUnpauseFailedIds(data.onUnpauseFailed)
					.addOnCloses(data.onClose)
					.addOnCloseFailedIds(data.onCloseFailed)
					.addOnBeats(data.onBeat)
					.addOnBeatFailedIds(data.onBeatFailed)
					.build(initialize = false)

				val baseActor = actor.asInstanceOf[BaseActor[Msg, State]]

				// Rebuild the behavior stack. Persisted top-first; push bottom-first
				// so the original top ends up on top. Skip unregistered ids.
				data.behaviorStack.reverse.foreach { pbehId =>
					if (Behaviors.isRegistered(pbehId)) baseActor.setBehavior(pbehId)
					else Logger.warn(data.id.str, s"Behavior $pbehId not registered, skipped during recovery")
				}

				// Enqueue recovered messages — skip malformed ones with a warning.
				val msgs = data.messages.flatMap { s =>
					sm.deserialize(s) match {
						case Some(m) => Some(m)
						case None =>
							Logger.warn(data.id.str, s"Failed to deserialize message, skipped: $s")
							None
					}
				}
				baseActor.enqueue(msgs)

				// Parent, system, and children are not re-linked in v1 — log at debug level.
				if (data.parent.nonEmpty)
					Logger.debug(data.id.str, s"Parent ${data.parent.str} not re-linked (v2 feature)")
				if (data.system.nonEmpty)
					Logger.debug(data.id.str, s"System ${data.system.str} not re-linked (v2 feature)")
				if (data.children.nonEmpty)
					Logger.debug(data.id.str, s"Children ${data.children.map(_.str)} not recovered (v2 feature)")
				if (!baseActor.initialize())
					Logger.warn(data.id.str, s"Recovery: initialize() returned false — onInit behaviors may have failed")
				actor
			}
		}
	}
}
