package io.github.makingthematrix.signals3

import java.io.{PrintWriter, StringWriter}
import java.time.{Instant, ZoneId}
import java.time.format.DateTimeFormatter
import scala.annotation.static

/**
	* The logging backend of the library. Every method takes the ''source'' of the message - the identity
	* of whoever emitted it (for an actor, its id) - alongside the message itself, so a backend can map
	* it to a logging category (an SLF4J logger name, for example) instead of parsing it out of the text.
	* An empty source is allowed and is rendered without a source part by [[BaseLogger]].
	*/
trait Logger {
	def trace(source: String, msg: String, timestamp: Long): Unit
	def debug(source: String, msg: String, timestamp: Long): Unit
	def info(source: String, msg: String, timestamp: Long): Unit
	def warn(source: String, msg: String, timestamp: Long): Unit
	def error(source: String, msg: String, timestamp: Long): Unit
	def error(source: String, msg: String, throwable: Throwable, timestamp: Long): Unit
}

abstract class BaseLogger extends Logger {
	protected def print(msg: String): Unit
	protected def tsString(ts: Long): String = ts.toString
	protected def sourceString(source: String): String = if (source.nonEmpty) s"$source: " else ""
	protected def str(level: String, source: String, msg: String, ts: Long): String =
		s"[${tsString(ts)}] $level: ${sourceString(source)}$msg\n"
	protected val stackTraceLines: Int = 10

	override def trace(source: String, msg: String, ts: Long): Unit = print(str("TRACE", source, msg, ts))
	override def debug(source: String, msg: String, ts: Long): Unit = print(str("DEBUG", source, msg, ts))
	override def info(source: String, msg: String, ts: Long): Unit = print(str("INFO", source, msg, ts))
	override def warn(source: String, msg: String, ts: Long): Unit = print(str("WARN", source, msg, ts))
	override def error(source: String, msg: String, ts: Long): Unit = print(str("ERROR", source, msg, ts))
	override def error(source: String, msg: String, throwable: Throwable, ts: Long): Unit =
		print(str("ERROR", source, s"$msg, ${throwable.getMessage}\n${stackTrace(throwable)}", ts))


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

	override protected def tsString(ts: Long): String =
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

	inline def trace(source: String, msg: String, ts: Long = System.currentTimeMillis()): Unit = instance.trace(source, msg, ts)
	inline def debug(source: String, msg: String, ts: Long = System.currentTimeMillis()): Unit = instance.debug(source, msg, ts)
	inline def info(source: String, msg: String, ts: Long = System.currentTimeMillis()): Unit = instance.info(source, msg, ts)
	inline def warn(source: String, msg: String, ts: Long = System.currentTimeMillis()): Unit = instance.warn(source, msg, ts)
	inline def error(source: String, msg: String, ts: Long): Unit = instance.error(source, msg, ts)
	inline def error(source: String, msg: String, throwable: Throwable, ts: Long): Unit = instance.error(source, msg, throwable, ts)
	inline def error(source: String, msg: String): Unit = instance.error(source, msg, System.currentTimeMillis())
	inline def error(source: String, msg: String, throwable: Throwable): Unit = instance.error(source, msg, throwable, System.currentTimeMillis())
}
