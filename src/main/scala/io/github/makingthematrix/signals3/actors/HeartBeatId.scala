package io.github.makingthematrix.signals3.actors

import io.github.makingthematrix.signals3.{IdGenerator, Identifiable}

opaque type HeartBeatId = String

object HeartBeatId {
	val Empty: HeartBeatId = ""

	given Conversion[HeartBeatId, Identifiable[HeartBeatId]] = (hbId: HeartBeatId) => new Identifiable[HeartBeatId]{
		override val id: HeartBeatId = hbId
	}
	
	inline def apply(): HeartBeatId = IdGenerator.generate()
	inline def apply(id: String): HeartBeatId = id
	inline def unapply(id: HeartBeatId): Option[String] = if (id.isEmpty) None else Some(id)
	inline def prefix(p: String): HeartBeatId = IdGenerator.generate(p)

	extension (id: HeartBeatId) {
		inline def emptyOrSame(otherId: HeartBeatId): Boolean = id.isEmpty || id == otherId
		inline def isEmpty: Boolean = id.isEmpty
		inline def nonEmpty: Boolean = !isEmpty
		inline def str: String = id
		inline def get: String = id
		inline def startsWith(prefix: String): Boolean = id.startsWith(prefix)
		inline def contains(prefix: String): Boolean = id.contains(prefix)
	}

	extension (str: String) {
		inline def hb: HeartBeatId = str
	}
}
