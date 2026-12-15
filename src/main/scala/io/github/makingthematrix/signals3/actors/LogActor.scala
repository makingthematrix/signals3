package io.github.makingthematrix.signals3.actors

import LogActor.*
import io.github.makingthematrix.signals3.{Behaviors, Logger}
import io.github.makingthematrix.signals3.Behaviors.PF

import scala.concurrent.ExecutionContext
import scala.util.chaining.scalaUtilChainingOps

final class LogActor private (override val id: ActorId, system: ActorSystem[?])(using ExecutionContext)
	extends ActorImpl[LogMsg, Unit](id, (), tags = Set(ActorTag.Log), parent = Some(LocalActorRef(system)), system = Some(system)) {
}

object LogActor {
	enum LogMsg {
		case Debug(msg: String)
		case Info(msg: String)
		case Warn(msg: String)
		case Error(msg: String)
	}

	import LogMsg.*
	import io.github.makingthematrix.signals3.PBehId.pbeh

	private val logPF: PF[LogMsg, Unit] = {
		case (Debug(msg), _) => Logger.debug(msg); None
		case (Info(msg), _) => Logger.info(msg); None
		case (Warn(msg), _) => Logger.warn(msg); None
		case (Error(msg), _) => Logger.error(msg); None
	}

	Behaviors.registerPBeh("default-logger".pbeh -> logPF)

	def apply(id: ActorId, system: ActorSystem[?])(using ExecutionContext): LogActor =
		new LogActor(id, system).tap { actor =>
			actor.setBehavior("default-logger".pbeh)
			actor.initialize()
		}

	inline def apply(system: ActorSystem[?])(using ExecutionContext): LogActor =
		apply(ActorId.prefix("logger-"), system)
}
