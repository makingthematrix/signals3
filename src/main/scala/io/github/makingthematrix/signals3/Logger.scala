package io.github.makingthematrix.signals3

import java.io.{PrintWriter, StringWriter}
import scala.annotation.static

trait Logger {
	def debug(msg: String, timestamp: Long): Unit
	def info(msg: String, timestamp: Long): Unit
	def warn(msg: String, timestamp: Long): Unit
	def error(msg: String, timestamp: Long): Unit
	def error(msg: String, throwable: Throwable, timestamp: Long): Unit
}

abstract class BaseLogger extends Logger {
	protected def print(msg: String): Unit
	protected def str(msg: String, ts: Long) = s"[$ts] $msg\n"
	protected val stackTraceLines: Int = 10

	override def debug(msg: String, ts: Long): Unit = print(str(s"DEBUG: $msg",ts))
	override def info(msg: String, ts: Long): Unit = print(str(s"INFO: $msg",ts))
	override def warn(msg: String, ts: Long): Unit = print(str(s"WARN: $msg",ts))
	override def error(msg: String, ts: Long): Unit = print(str(s"ERROR: $msg",ts))
	override def error(msg: String, throwable: Throwable, ts: Long): Unit =
		print(str(s"ERROR: $msg, ${throwable.getMessage}\n${stackTrace(throwable)}", ts))


	private def stackTrace(throwable: Throwable): String = {
		val result = new StringWriter
		throwable.printStackTrace(new PrintWriter(result))
		result.toString.split('\n').take(stackTraceLines).mkString("\n")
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

	inline def debug(msg: String, ts: Long = System.currentTimeMillis()): Unit = instance.debug(msg, ts)
	inline def info(msg: String, ts: Long = System.currentTimeMillis()): Unit = instance.info(msg, ts)
	inline def warn(msg: String, ts: Long = System.currentTimeMillis()): Unit = instance.warn(msg, ts)
	inline def error(msg: String, ts: Long): Unit = instance.error(msg, ts)
	inline def error(msg: String, throwable: Throwable, ts: Long): Unit = instance.error(msg, throwable, ts)
	inline def error(msg: String): Unit = instance.error(msg, System.currentTimeMillis())
	inline def error(msg: String, throwable: Throwable): Unit = instance.error(msg, throwable, System.currentTimeMillis())
}
