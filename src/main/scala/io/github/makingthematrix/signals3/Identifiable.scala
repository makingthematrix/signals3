package io.github.makingthematrix.signals3

trait Identifiable[Id] {
	def id: Id
}

object Identifiable {
	extension [Id, K <: Identifiable[Id]](ks: Iterable[K]) {
		def toKeyMap: Map[Id, K] = ks.map(k => k.id -> k).toMap[Id, K]
	}
}