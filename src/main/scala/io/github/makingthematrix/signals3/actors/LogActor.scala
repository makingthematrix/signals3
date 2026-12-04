package io.github.makingthematrix.signals3.actors

import LogActor.*

import scala.concurrent.ExecutionContext

class LogActor(override val id: String, parent: ActorRef[LogMsg], system: ActorSystem[LogMsg, ?])(using ExecutionContext)
	extends ActorImpl[LogMsg, Unit](id, (), tags = Set(ActorTag.Log), parent = Some(parent), system = Some(system)) {

}

object LogActor {
	enum LogMsg {
		case Debug(msg: String)
		case Info(msg: String)
		case Warn(msg: String)
		case Error(msg: String)
	}
}
