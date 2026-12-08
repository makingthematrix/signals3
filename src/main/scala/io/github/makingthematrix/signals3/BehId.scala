package io.github.makingthematrix.signals3

type BehId = String // this is not opaque on purpose, to aid naming behaviors - type strictness is hardly important here
// Also, all three: Beh, TBeh, and PBeh, share the same BehId type. There should be enough automatically generated unique
// identifiers for this to be okay, and they will be looked up only in the logs, for debugging, so it's better if there
// are no two identifiers of the same name. Less confusing this way.

object BehId {
	inline def apply(): BehId = IdGenerator.generate()
	inline def apply(id: String): BehId = id
	inline def prefix(p: String): BehId= IdGenerator.generate(p)

	extension (id: BehId) {
		inline def emptyOrSame(otherId: BehId): Boolean = id.isEmpty || id == otherId
	}
}
