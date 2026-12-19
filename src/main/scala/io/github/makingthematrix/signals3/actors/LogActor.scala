package io.github.makingthematrix.signals3.actors

import LogActor.*
import ActorId.*
import io.github.makingthematrix.signals3.Behaviors
import io.github.makingthematrix.signals3.Behaviors.PF
import io.github.makingthematrix.signals3.Logger.*

import scala.concurrent.ExecutionContext
import scala.util.chaining.scalaUtilChainingOps

/**
	* The state of the LogActor is of type Boolean. Its only purpose is to hold a flag informing if debug
	* and trace messages should be logged - both are dropped unless the flag is on, trace being the more
	* verbose of the two. This functionality might expand in the future but for now this is enough.
	*/
final class LogActor private (override val id: ActorId, system: ActorSystem[?])(using ExecutionContext)
	extends ActorImpl[LogMsg, Boolean](id, _state = false, tags = Set(ActorTag.Log), parent = Some(LocalActorRef(system)), system = Some(system))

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



	private val logPF: PF[LogMsg, Boolean] = {
		case (Trace(id, msg, ts), a)            => if (a.state) trace(id.str, msg, ts); None
		case (Debug(id, msg, ts), a)            => if (a.state) debug(id.str, msg, ts); None
		case (Info(id, msg, ts), _)             => info(id.str, msg, ts); None
		case (Warn(id, msg, ts), _)             => warn(id.str, msg, ts); None
		case (Error(id, msg, None, ts), _)      => error(id.str, msg, ts); None
		case (Error(id, msg, Some(err), ts), _) => error(id.str, msg, err, ts); None
		case (SetDebugLogging(flag), a)         => a.state = flag; None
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
