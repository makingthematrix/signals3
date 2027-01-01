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

/** Computes the stable runtime-class keys stored in [[ActorData]]. Original construction needs no registry. */
private[actors] object TypeKey {
	def of(tag: ClassTag[?]): String = tag.runtimeClass.getName
}

/**
	* A versioned snapshot of an actor and its local topology metadata. Regular-message and
	* system-message queues are deliberately excluded.
	*
	* Id fields use their opaque types (`ActorId`, `PBehId`, `BehId | TBehId`, `FailId`,
	* `HeartBeatId`) — all `String` at runtime, so JSON serialization works without custom
	* serializers. Use `.str` on any id to get its string form. An empty id (e.g. `ActorId.Empty`)
	* signifies the absence of a value where the field rules allow it.
	*
	* @param version schema version, not a generation identifier; only [[ActorData.CurrentVersion]] is accepted
	* @param id the actor's id
	* @param msgTag the Msg runtime-class key computed by [[TypeKey]]
	* @param stateTag the State runtime-class key computed by [[TypeKey]]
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
	* @param heartbeatId the persistence id of the heartbeat strategy (see [[HeartBeatStrategy]])
	* @param children child ids paired with their Msg runtime-class keys
	* @param parent the parent actor's id; empty if none
	* @param system the mandatory actor system's id; a system record names itself
	* @param tags the effective registration-tag names
	* @param useSerialDispatch whether the actor uses a serial dispatch queue
	* @param persistOnClose whether closing the actor triggers persistence
	* @param isSystem whether this is an ActorSystem record
	* @param actorRefs the ActorSystem registry manifest as id/Msg-key pairs, including the system itself
	* @param systems peer system ids only; peer tags and connections are not restored in v2
	*/
final case class ActorData(
	version: Int = ActorData.CurrentVersion,
	id: ActorId,
	msgTag: String,
	stateTag: String,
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
	children: Set[(ActorId, String)],
	parent: ActorId,
	tags: Set[String],
	useSerialDispatch: Boolean,
	persistOnClose: Boolean,
	isSystem: Boolean,
	actorRefs: Set[(ActorId, String)],
	systems: Set[ActorId]
)

/** Companion of [[ActorData]] — holds the schema version constant. */
object ActorData {
	/** The schema version this library writes and accepts on recovery. */
	final val CurrentVersion: Int = 2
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
	/** Loads the snapshot for the given actor id, or `Failure(Actor.InvalidIdException)` if none exists. */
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
		* Recovers an ordinary actor into `targetSystem` using the current [[Persist]] backend.
		* Validation covers version, id, target system, kind-specific fields, caller type keys,
		* and topology manifests before any actor is constructed. State and behavior metadata are
		* restored through [[ActorBuilder]]; queues start empty and parent/child/registry links are
		* left to the dedicated linking phases. Unregistered behavior ids and unknown tags retain
		* their current warn/skip behavior until registry-based recovery is implemented.
		*/
	def recover[Msg : {ClassTag, Serializer}, State : {ClassTag, Serializer}](actorId: ActorId, targetSystem: ActorSystem[?])
	                                                                         (using ExecutionContext): Try[Actor[Msg, State] & Closeable & Pausable] =
		instance
			.recover(actorId)
			.flatMap { data => validate[Msg, State](actorId, data) }
			.flatMap { data => recoverFromData(data, targetSystem) }

	/** The failure returned when persisted data cannot be deserialized. */
	final case class DeserializationException(actorId: ActorId, field: String)
		extends IllegalStateException(s"Cannot deserialize $field for actor $actorId")

	/** The failure returned when persisted data fails schema, identity, type-key, or topology validation. */
	final case class ValidationException(actorId: ActorId, reason: String)
		extends IllegalStateException(s"Invalid persisted data for actor $actorId: $reason")

	def validate[Msg : ClassTag, State : ClassTag](requestedId: ActorId, data: ActorData): Try[ActorData] = {
		inline def fail(reason: String): Try[Unit] = Failure(ValidationException(requestedId, reason))
		inline def check(p: => Boolean, msg: String): Try[Unit] = if (p) Success(()) else fail(msg)

		def checkEntries(entries: Set[(ActorId, String)], label: String): Try[Unit] =
			if (entries.exists { t => t._1.isEmpty || t._2.isEmpty }) fail(s"$label contains an empty actor id or Msg key")
			else if (entries.map(_._1).size != entries.size) fail(s"$label contains a duplicate actor id")
			else Success(())

		for {
			_ <- checkEntries(data.children, "children")
			_ <- checkEntries(data.actorRefs, "actorRefs")
			_ <- check(data.version == ActorData.CurrentVersion, s"unsupported schema version ${data.version} (supported: ${ActorData.CurrentVersion})")
			_ <- check(data.id == requestedId, s"id mismatch: the recovery requested $requestedId but got data for ${data.id.str}")
			msgTypeKey = TypeKey.of(summon[ClassTag[Msg]])
			_ <- check(data.msgTag == msgTypeKey, s"msgTag mismatch: expected $msgTypeKey but got ${data.msgTag}")
			stateTypeKey = TypeKey.of(summon[ClassTag[State]])
			_ <- check(data.isSystem || data.stateTag == stateTypeKey, s"stateTag mismatch: expected $stateTypeKey but got ${data.stateTag}")
		} yield data
	}

	private def recoverFromData[Msg : {ClassTag, Serializer}, State : {ClassTag, Serializer}](data: ActorData, targetSystem: ActorSystem[?])
	                                                                                         (using ExecutionContext): Try[Actor[Msg, State] & Closeable & Pausable] = {
		// Resolve tags — unknown (user-defined) tags are skipped with a warning until
		// registry-based tag resolution replaces this path.
		val tags = data.tags.flatMap(ActorTag.tagFromName)
		val unknownTags = data.tags -- tags.map(_.name)
		if (unknownTags.nonEmpty)
			Logger.warn(data.id.str, s"Unknown tags skipped during recovery: $unknownTags")

		val ss = summon[Serializer[State]]
		ss.deserialize(data.state) match {
			case None => Failure(DeserializationException(data.id, "state"))
			case Some(state) => Try {
				val actor = ActorBuilder[Msg, State](state)
					.withId(data.id)
					.withSystem(targetSystem)
					.withHeartbeatId(data.heartbeatId)
					.withTags(tags)
					.withSerialDispatchIf(data.useSerialDispatch)
					.withPersistOnCloseIf(data.persistOnClose)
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

				// Persisted top-first; push bottom-first so the original top ends up on top.
				data.behaviorStack.reverse.foreach { pbehId =>
					if (Behaviors.isRegistered(pbehId)) actor.setBehavior(pbehId)
					else Logger.warn(data.id.str, s"Behavior $pbehId not registered, skipped during recovery")
				}

				if (!actor.initialize())
					Logger.warn(data.id.str, s"Recovery: initialize() returned false — onInit behaviors may have failed")
				actor
			}
		}
	}
}
