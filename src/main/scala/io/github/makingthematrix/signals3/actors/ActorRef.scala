package io.github.makingthematrix.signals3.actors

import io.github.makingthematrix.signals3.CloseableFuture
import scala.Conversion.into

trait ActorRef[Msg] {
	private[actors] def registrationIdentity: AnyRef = this

	def ask(msg: SystemMsg): CloseableFuture[SystemMsg]
	inline def ?(msg: SystemMsg): CloseableFuture[SystemMsg] = ask(msg)
	
	def tell(msg: SystemMsg): Unit
	inline def !(msg: SystemMsg): Unit = tell(msg)
	
	def tell(msg: into[Msg]): Unit
	inline def !(msg: into[Msg]): Unit = tell(msg)

	def ask(msg: into[Msg]): CloseableFuture[Msg]
	inline def ?(msg: into[Msg]): CloseableFuture[Msg] = ask(msg)
	
	val path: ActorPath
	val isLocal: Boolean
	val id: String
}

// Local actor reference - direct to Actor instance
class LocalActorRef[Msg] private[actors] (private val actor: Actor[Msg, ?]) extends ActorRef[Msg] {
	private[actors] override def registrationIdentity: AnyRef = actor

	override def ask(msg: SystemMsg): CloseableFuture[SystemMsg] = actor.ask(msg)
	override def tell(msg: SystemMsg): Unit = actor.tell(msg)
	
	override def tell(msg: into[Msg]): Unit = actor.tell(msg)
	override def ask(msg: into[Msg]): CloseableFuture[Msg] = actor.ask(msg)
	
	override val path: ActorPath = ActorPath.Local(actor.id)
	override val isLocal: Boolean = true
	override val id: String = actor.id
}

object LocalActorRef {
	def apply[Msg](actor: Actor[Msg, ?]): LocalActorRef[Msg] = new LocalActorRef(actor)
}

// Remote actor reference - proxies to remote actor
class RemoteActorRef[Msg] private[actors](val path: ActorPath.Remote, private val system: RemoteSystem[Msg]) extends ActorRef[Msg]{
	override def ask(msg: SystemMsg): CloseableFuture[SystemMsg] = system.ask(msg, path)
	override def tell(msg: SystemMsg): Unit = system.tell(msg, path)
	
	override def tell(msg: into[Msg]): Unit = system.tell(msg, path)
	override def ask(msg: into[Msg]): CloseableFuture[Msg] = system.ask(msg, path)

	override val isLocal: Boolean = false
	override val id: String = path.actorId
}
