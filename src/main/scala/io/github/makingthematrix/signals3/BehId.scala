package io.github.makingthematrix.signals3

opaque type BehId = String 
// All three: Beh, TBeh, and PBeh, share the same BehId type. There should be enough automatically generated unique
// identifiers for this to be okay, and they will be looked up only in the logs, for debugging, so it's better if there
// are no two identifiers of the same name. Less confusing this way.

object BehId {
	val Empty: BehId = ""
	
	inline def apply(): BehId = IdGenerator.generate()
	inline def apply(id: String): BehId = id
	inline def unapply(id: BehId): Option[String] = if (id.isEmpty) None else Some(id)
	inline def prefix(p: String): BehId = IdGenerator.generate(p)
	
	extension (id: BehId) {
		inline def emptyOrSame(otherId: BehId): Boolean = id.isEmpty || id == otherId
		inline def isEmpty: Boolean = id.isEmpty
		inline def nonEmpty: Boolean = !isEmpty
		inline def str: String = id
		inline def get: String = id
		inline def startsWith(prefix: String): Boolean = id.startsWith(prefix)
		inline def contains(prefix: String): Boolean = id.contains(prefix)
	}

	extension (str: String) {
		inline def beh: BehId = str
	}
}
