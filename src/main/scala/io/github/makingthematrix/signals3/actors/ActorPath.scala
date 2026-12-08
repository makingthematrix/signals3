package io.github.makingthematrix.signals3.actors

import scala.annotation.static

sealed trait ActorPath {
	val actorId: ActorId
	val systemId: ActorId
	// a def, not a val: evaluating it in the trait constructor would see the subclass vals as null
	def asString: String = s"$systemId://$actorId"
}

object ActorPath {
	@static private val LocalPattern = """local://(.+)""".r
	@static private val RemotePattern = """([^/:]+)://(.+)""".r

	// Local actor within the same actor system
	final case class Local(actorId: ActorId) extends ActorPath {
		val systemId: ActorId = ""
	}

	// Remote actor in a different JVM/process
	final case class Remote(systemId: ActorId, actorId: ActorId) extends ActorPath

	val Direct: Local = Local("")
	
	def parse(path: String): Option[ActorPath] = path match {
		case ""                        => Some(Direct)
		case LocalPattern(actorId)     => Some(Local(actorId))
		case RemotePattern(system, id) => Some(Remote(system, id))
		case _ => None
	}
}