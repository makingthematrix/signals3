package io.github.makingthematrix.signals3.actors

import LogActor.*
import io.github.makingthematrix.signals3.{Behaviors, Logger}
import io.github.makingthematrix.signals3.Behaviors.PF

import scala.concurrent.ExecutionContext
import scala.util.chaining.scalaUtilChainingOps

/**
	* The state of the LogActor is of type Boolean. Its only purpose is to hold a flag informing if debug messages should be logged.
	* This functionality might expand in the future but for now this is enough.
	*/
final class LogActor private (override val id: ActorId, system: ActorSystem[?])(using ExecutionContext)
	extends ActorImpl[LogMsg, Boolean](id, _state = false, tags = Set(ActorTag.Log), parent = Some(LocalActorRef(system)), system = Some(system)) {
}

object LogActor {
	enum LogMsg {
		case Debug(msg: String)
		case Info(msg: String)
		case Warn(msg: String)
		case Error(msg: String, error: Option[Throwable] = None)
		case SetDebugLogging(flag: Boolean)
	}

	import LogMsg.*
	import io.github.makingthematrix.signals3.PBehId.pbeh

	private val logPF: PF[LogMsg, Boolean] = {
		case (Debug(msg), a) if a.state => Logger.debug(msg); None
		case (Debug(_), _)              => None
		case (Info(msg), _)             => Logger.info(msg); None
		case (Warn(msg), _)             => Logger.warn(msg); None
		case (Error(msg, None), _)      => Logger.error(msg); None
		case (Error(msg, Some(err)), _) => Logger.error(msg, err); None
		case (SetDebugLogging(flag), a) => a.state = flag; None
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
