package io.github.makingthematrix.signals3.actors

import io.github.makingthematrix.signals3.IdGenerator

opaque type ActorId = String

object ActorId {
	val Empty: ActorId = ""

	inline def apply(): ActorId = IdGenerator.generate()
	inline def apply(id: String): ActorId = id
	inline def unapply(id: ActorId): Option[String] = if (id.isEmpty) None else Some(id)
	inline def prefix(p: String): ActorId = IdGenerator.generate(p)

	extension (id: ActorId) {
		inline def emptyOrSame(otherId: ActorId): Boolean = id.isEmpty || id == otherId
		inline def isEmpty: Boolean = id.isEmpty
		inline def nonEmpty: Boolean = !isEmpty
		inline def str: String = id
		inline def get: String = id
		inline def startsWith(prefix: String): Boolean = id.startsWith(prefix)
		inline def contains(prefix: String): Boolean = id.contains(prefix)
	}

	extension (str: String) {
		inline def act: ActorId = str
	}
}
