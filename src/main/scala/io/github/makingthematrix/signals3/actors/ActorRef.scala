package io.github.makingthematrix.signals3.actors

import io.github.makingthematrix.signals3.{CloseableFuture, Identifiable}
import io.github.makingthematrix.signals3.actors.SystemMsg.RegisterAsChild

import scala.Conversion.into
import scala.reflect.ClassTag

/** Addresses one actor, locally or through a remote system. After discovery, use `Ref.as[Msg]`
  * once to obtain a reference for repeated typed sends.
  * @tparam Msg the declared protocol, normally a non-generic enum or hierarchy root; see [[Actor]]. */
trait ActorRef[Msg] extends Identifiable[ActorId] {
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
	val id: ActorId
}

/** A registry entry accepts a reference of any message type and stores its declared tag alongside it.
  * Typed lookup and delivery require equal tags, not a subtype or a matching message value.
  * `ClassTag` cannot distinguish erased type arguments. */
private[actors] type AnyActorRef = (ref: ActorRef[?], msgTag: ClassTag[?])

private[actors] object AnyActorRef {
	inline def apply[Msg](actor: Actor[Msg, ?])(using tag: ClassTag[Msg]): AnyActorRef = (LocalActorRef(actor), tag)
	inline def apply[Msg](ref: ActorRef[Msg])(using tag: ClassTag[Msg]): AnyActorRef = (ref, tag)
	inline def apply[Msg](reg: RegisterAsChild[Msg]): AnyActorRef = (reg.ref, reg.msgTag)
	
	extension (entry: AnyActorRef) {
		inline def id: ActorId = entry.ref.id

		inline def as[M](using tag: ClassTag[M]): Option[ActorRef[M]] =
			if (entry.msgTag == tag) Some(entry.ref.asInstanceOf[ActorRef[M]]) else None

		/** Rebuilds a lookup response with the tag recorded at registration. */
		inline def toRef: SystemMsg.Ref[?] = entry.ref match {
			case ref: ActorRef[m] => SystemMsg.Ref(ref)(using entry.msgTag.asInstanceOf[ClassTag[m]])
		}
	}

	inline def mismatch[Msg](actorId: ActorId, expected: ClassTag[?], msg: Msg): String =
		s"actor $actorId works with messages of the type $expected and can't take: $msg"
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
	override val id: ActorId = actor.id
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
	override val id: ActorId = path.actorId
}
