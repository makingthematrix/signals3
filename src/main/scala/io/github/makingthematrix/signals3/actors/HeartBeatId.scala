package io.github.makingthematrix.signals3.actors

import io.github.makingthematrix.signals3.{IdGenerator, Identifiable}

/** The persistence id of a [[HeartBeatStrategy]]. For `Linear`/`Reactive` strategies this is
  * the serialized form (e.g. `"linear:100:5000"`); for custom strategies it is the registry id
  * in [[HeartBeatStrategy]]. An empty id signifies the absence of a strategy.
  * See [[HeartBeatStrategy.idOf]] and [[HeartBeatStrategy.strategyOf]] for the conversion. */
opaque type HeartBeatId = String

/** Constructors and extensions for [[HeartBeatId]]. */
object HeartBeatId {
	/** The empty id — signifies the absence of a heartbeat strategy. */
	val Empty: HeartBeatId = ""

	given Conversion[HeartBeatId, Identifiable[HeartBeatId]] = (hbId: HeartBeatId) => new Identifiable[HeartBeatId]{
		override val id: HeartBeatId = hbId
	}

	/** Generates a new unique id. */
	inline def apply(): HeartBeatId = IdGenerator.generate()
	/** Wraps a string as a [[HeartBeatId]]. */
	inline def apply(id: String): HeartBeatId = id
	/** Extracts the underlying string; empty id gives `None`. */
	inline def unapply(id: HeartBeatId): Option[String] = if (id.isEmpty) None else Some(id)
	/** Generates a new unique id with the given prefix. */
	inline def prefix(p: String): HeartBeatId = IdGenerator.generate(p)

	extension (id: HeartBeatId) {
		inline def emptyOrSame(otherId: HeartBeatId): Boolean = id.isEmpty || id == otherId
		inline def isEmpty: Boolean = id.isEmpty
		inline def nonEmpty: Boolean = !isEmpty
		/** The underlying string form. */
		inline def str: String = id
		inline def get: String = id
		inline def startsWith(prefix: String): Boolean = id.startsWith(prefix)
		inline def contains(prefix: String): Boolean = id.contains(prefix)
	}

	extension (str: String) {
		/** Wraps a string as a [[HeartBeatId]]. */
		inline def hb: HeartBeatId = str
	}
}
