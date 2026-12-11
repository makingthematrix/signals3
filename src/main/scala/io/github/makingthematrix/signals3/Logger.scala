package io.github.makingthematrix.signals3

import scala.annotation.static

trait Logger {
	def debug(msg: String): Unit
	def info(msg: String): Unit
	def warn(msg: String): Unit
	def error(msg: String): Unit
	def error(msg: String, throwable: Throwable): Unit
}

trait BaseLogger extends Logger {
	protected def print(msg: String): Unit

	override def debug(msg: String): Unit = print(s"DEBUG: $msg\n")
	override def info(msg: String): Unit = print(s"INFO: $msg\n")
	override def warn(msg: String): Unit = print(s"WARN: $msg\n")
	override def error(msg: String): Unit = print(s"ERROR: $msg\n")
	override def error(msg: String, throwable: Throwable): Unit = {
		print(s"ERROR: $msg, ${throwable.getMessage}\n")
		throwable.printStackTrace()
	}
}

class PrintlnLogger extends BaseLogger {
	override def print(msg: String): Unit = System.out.print(msg)
}

class SilentLogger extends BaseLogger {
	override protected def print(msg: String): Unit = {}
}

object Logger {
	@static private val silentLogger = SilentLogger()

	@volatile private var instance: Logger = silentLogger
	inline def set(logger: Logger): Unit = { instance = logger }
	inline def apply(): Logger = instance
	inline def reset(): Unit = { instance = silentLogger }

	inline def debug(msg: String): Unit = instance.debug(msg)
	inline def info(msg: String): Unit = instance.info(msg)
	inline def warn(msg: String): Unit = instance.warn(msg)
	inline def error(msg: String): Unit = instance.error(msg)
	inline def error(msg: String, throwable: Throwable): Unit = instance.error(msg, throwable)
}
