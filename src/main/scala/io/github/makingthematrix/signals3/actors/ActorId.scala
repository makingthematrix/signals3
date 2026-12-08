package io.github.makingthematrix.signals3.actors

import io.github.makingthematrix.signals3.IdGenerator

type ActorId = String // this is not opaque on purpose, to aid naming actors - type strictness is hardly important here

object ActorId {
	inline def apply(): ActorId = IdGenerator.generate()
	inline def apply(id: String): ActorId = id
	inline def prefix(p: String): ActorId = IdGenerator.generate(p)
	
	extension (id: ActorId) {
		inline def emptyOrSame(otherId: ActorId): Boolean = id.isEmpty || id == otherId
	}
}
