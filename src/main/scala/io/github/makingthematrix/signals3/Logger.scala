package io.github.makingthematrix.signals3

import java.io.{PrintWriter, StringWriter}
import java.time.{Instant, ZoneId}
import java.time.format.DateTimeFormatter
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

/**
	* A [[BaseLogger]] which prints log messages to stdout. By default the timestamp of a message is rendered
	* as raw epoch milliseconds, like in [[BaseLogger]]. If `dateTimeFormat` is given, the timestamp is instead
	* formatted according to that format, interpreted in `zoneId` (the system default zone when not given).
	* See [[PrintlnLogger.fullFormat]] and [[PrintlnLogger.shortFormat]] for the ready-made formats.
	*
	* @param dateTimeFormat the format of the rendered timestamp; `None` (the default) keeps raw epoch millis
	* @param zoneId the time zone in which timestamps are interpreted; relevant only if `dateTimeFormat` uses zone or offset fields
	*/
class PrintlnLogger(dateTimeFormat: Option[DateTimeFormatter] = None, zoneId: ZoneId = ZoneId.systemDefault()) extends BaseLogger {
	override def print(msg: String): Unit = System.out.print(msg)

	override protected def str(msg: String, ts: Long): String = s"[${tsString(ts)}] $msg\n"

	private def tsString(ts: Long): String =
		dateTimeFormat.fold(ts.toString)(_.format(Instant.ofEpochMilli(ts).atZone(zoneId)))
}

object PrintlnLogger {
	/** The full date-time format: "yyyy-MM-dd HH:mm:ss.SSS [z]", e.g. "2025-06-15 13:45:21.123 [CEST]".
		* The zone field of the pattern is resolved in the zone of the logger (the system default, unless a `zoneId` is given).
		*/
	val fullFormat: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS '['z']'")

	/** The short date-time format, for shorter logs: "HH:mm:ss.SSS", e.g. "13:45:21.123".
		*/
	val shortFormat: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm:ss.SSS")

	/** Creates a logger which formats timestamps with the given date-time format.
		*/
	def apply(dateTimeFormat: DateTimeFormatter): PrintlnLogger = new PrintlnLogger(Some(dateTimeFormat))

	/** Creates a logger which formats timestamps with the given date-time pattern, e.g. "yyyy-MM-dd HH:mm:ss.SSS".
		* An invalid pattern throws during the construction of the logger - immediately, and not at a logging call.
		*/
	def apply(pattern: String): PrintlnLogger = apply(DateTimeFormatter.ofPattern(pattern))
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
