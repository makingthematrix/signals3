package io.github.makingthematrix.signals3

opaque type BehId = String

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

opaque type FailId = String

object FailId {
	val Empty: FailId = ""

	inline def apply(): FailId = IdGenerator.generate()
	inline def apply(id: String): FailId = id
	inline def unapply(id: FailId): Option[String] = if (id.isEmpty) None else Some(id)
	inline def prefix(p: String): FailId = IdGenerator.generate(p)

	extension (id: FailId) {
		inline def emptyOrSame(otherId: FailId): Boolean = id.isEmpty || id == otherId
		inline def isEmpty: Boolean = id.isEmpty
		inline def nonEmpty: Boolean = !isEmpty
		inline def str: String = id
		inline def get: String = id
		inline def startsWith(prefix: String): Boolean = id.startsWith(prefix)
		inline def contains(prefix: String): Boolean = id.contains(prefix)
	}

	extension (str: String) {
		inline def fail: FailId = str
	}
}

opaque type TBehId = String

object TBehId {
	val Empty: TBehId = ""

	inline def apply(): TBehId = IdGenerator.generate()
	inline def apply(id: String): TBehId = id
	inline def unapply(id: TBehId): Option[String] = if (id.isEmpty) None else Some(id)
	inline def prefix(p: String): TBehId = IdGenerator.generate(p)

	extension (id: TBehId) {
		inline def emptyOrSame(otherId: TBehId): Boolean = id.isEmpty || id == otherId
		inline def isEmpty: Boolean = id.isEmpty
		inline def nonEmpty: Boolean = !isEmpty
		inline def str: String = id
		inline def get: String = id
		inline def startsWith(prefix: String): Boolean = id.startsWith(prefix)
		inline def contains(prefix: String): Boolean = id.contains(prefix)
	}

	extension (str: String) {
		inline def tbeh: TBehId = str
	}
}

opaque type PBehId = String

object PBehId {
	val Empty: PBehId = ""

	inline def apply(): PBehId = IdGenerator.generate()
	inline def apply(id: String): PBehId = id
	inline def unapply(id: PBehId): Option[String] = if (id.isEmpty) None else Some(id)
	inline def prefix(p: String): PBehId = IdGenerator.generate(p)

	extension (id: PBehId) {
		inline def emptyOrSame(otherId: PBehId): Boolean = id.isEmpty || id == otherId
		inline def isEmpty: Boolean = id.isEmpty
		inline def nonEmpty: Boolean = !isEmpty
		inline def str: String = id
		inline def get: String = id
		inline def startsWith(prefix: String): Boolean = id.startsWith(prefix)
		inline def contains(prefix: String): Boolean = id.contains(prefix)
	}

	extension (str: String) {
		inline def pbeh: PBehId = str
	}
}
