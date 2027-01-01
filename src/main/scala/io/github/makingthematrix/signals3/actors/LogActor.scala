package io.github.makingthematrix.signals3.actors

import ActorId.*
import io.github.makingthematrix.signals3.Behaviors
import io.github.makingthematrix.signals3.Behaviors.PF
import io.github.makingthematrix.signals3.Logger.*

import scala.concurrent.ExecutionContext
import scala.util.chaining.scalaUtilChainingOps

type LogActor = BaseActor[LogActor.LogMsg, Unit]

object LogActor {
	enum LogMsg {
		case Trace(actorId: ActorId, msg: String, timestamp: Long = System.currentTimeMillis())
		case Debug(actorId: ActorId, msg: String, timestamp: Long = System.currentTimeMillis())
		case Info(actorId: ActorId, msg: String, timestamp: Long = System.currentTimeMillis())
		case Warn(actorId: ActorId, msg: String, timestamp: Long = System.currentTimeMillis())
		case Error(actorId: ActorId, msg: String, error: Option[Throwable] = None, timestamp: Long = System.currentTimeMillis())
		case SetDebugLogging(flag: Boolean)
	}

	import LogMsg.*
	import io.github.makingthematrix.signals3.PBehId.pbeh

	// Log messages are internal infrastructure — persisting them is not supported.
	// This satisfies the Serializer context bound on BaseActor.
	given Serializer[LogMsg] = Serializer.noSerializer[LogMsg]

	private val logPF: PF[LogMsg, Unit] = {
		case (Trace(id, msg, ts), _)             => trace(id.str, msg, ts); None
		case (Debug(id, msg, ts), _)             => debug(id.str, msg, ts); None
		case (Info(id, msg, ts), _)              => info(id.str, msg, ts); None
		case (Warn(id, msg, ts), _)              => warn(id.str, msg, ts); None
		case (Error(id, msg, None, ts), _)       => error(id.str, msg, ts); None
		case (Error(id, msg, Some(err), ts), _)  => error(id.str, msg, err, ts); None
		case (SetDebugLogging(flag), a) if !flag =>
			a.unwindBehavior()
			a.setBehavior("default-logger-no-debug".pbeh)
			None
		case _ => None
	}

	private val logPFNoDebug: PF[LogMsg, Unit] = {
		case (Info(id, msg, ts), _)             => info(id.str, msg, ts); None
		case (Warn(id, msg, ts), _)             => warn(id.str, msg, ts); None
		case (Error(id, msg, None, ts), _)      => error(id.str, msg, ts); None
		case (Error(id, msg, Some(err), ts), _) => error(id.str, msg, err, ts); None
		case (SetDebugLogging(flag), a) if flag =>
			a.unwindBehavior()
			a.setBehavior("default-logger".pbeh)
			None
		case _ => None
	}

	def apply(id: ActorId, system: ActorSystem[?])(using ExecutionContext): LogActor = {
		if (!Behaviors.isRegistered("default-logger".pbeh)) {
			Behaviors.registerPBeh[LogMsg, Unit]("default-logger".pbeh -> logPF)
			Behaviors.registerPBeh[LogMsg, Unit]("default-logger-no-debug".pbeh -> logPFNoDebug)
		}
		new BaseActor[LogMsg, Unit](id, (), system, tags = Set(ActorTag.Log)).tap { actor =>
			actor.setBehavior("default-logger-no-debug".pbeh)
			actor.initialize()
		}
	}

	inline def apply(system: ActorSystem[?])(using ExecutionContext): LogActor =
		apply(ActorId.prefix("logger-"), system)

	inline def apply()(using ExecutionContext): LogActor =
		apply(ActorId.prefix("logger-"), ActorSystem.defSystem)
}
