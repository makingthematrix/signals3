package io.github.makingthematrix.signals3.log4s

import io.github.makingthematrix.signals3.Logger
import org.log4s.{MDC, getLogger}

import java.util.concurrent.ConcurrentHashMap

/**
 * A [[Logger]] backend which delegates to [log4s](https://github.com/Log4s/log4s), the SLF4J
 * façade for Scala. Plug it in with one call - `Logger.set(Log4sLogger())`. The core library
 * keeps no dependency on log4s: this module is the only place where the two meet.
 *
 * The mapping:
 * - the ''source'' of a message becomes the log4s logger category (`org.log4s.getLogger(source)`),
 *   so an actor's reports land under its own id and can be filtered, routed or levelled per actor
 *   in the SLF4J backend; an empty source falls back to `defaultSource`;
 * - the ''timestamp'' cannot be set on an SLF4J event - the backend stamps the processing time -
 *   so it is published in the MDC under `timestampMdcKey` for the duration of the call; render it
 *   with the backend's MDC pattern (e.g. `%X{timestamp}` in logback) to keep the event time, and
 *   pass `None` to disable the mapping;
 * - a ''throwable'' goes as `logger.error(t)(msg)`, the log4s idiom.
 *
 * Two debug filters stay independent and must be aligned by the user: the LogActor's
 * `SetDebugLogging` flag and the backend's level - or debug messages are dropped at one of the two.
 *
 * @param defaultSource the logger category for messages arriving with an empty source
 * @param timestampMdcKey the MDC key carrying the message timestamp (epoch millis, as a string)
 *                        during the call; `None` disables the timestamp mapping
 */
class Log4sLogger(defaultSource: String = "signals3",
                  timestampMdcKey: Option[String] = Some("timestamp")) extends Logger {

  // org.log4s.getLogger(name) asks the SLF4J factory on every call; the factory caches the
  // underlying logger, but the wrapper allocation and the lookup are saved by keeping one
  // log4s logger per category here.
  private val loggers = new ConcurrentHashMap[String, org.log4s.Logger]()

  private def logger(source: String): org.log4s.Logger = {
    val category = if (source.nonEmpty) source else defaultSource
    loggers.computeIfAbsent(category, name => getLogger(name))
  }

  // MDC.withCtx restores the previous value of the key after the call, so a caller's own
  // MDC entry under the same key survives a log call.
  private def at[A](timestamp: Long)(f: => A): A = timestampMdcKey match {
    case Some(key) => MDC.withCtx(key -> timestamp.toString)(f)
    case None      => f
  }

  override def trace(source: String, msg: String, timestamp: Long): Unit =
    at(timestamp) { logger(source).trace(msg) }

  override def debug(source: String, msg: String, timestamp: Long): Unit =
    at(timestamp) { logger(source).debug(msg) }

  override def info(source: String, msg: String, timestamp: Long): Unit =
    at(timestamp) { logger(source).info(msg) }

  override def warn(source: String, msg: String, timestamp: Long): Unit =
    at(timestamp) { logger(source).warn(msg) }

  override def error(source: String, msg: String, timestamp: Long): Unit =
    at(timestamp) { logger(source).error(msg) }

  override def error(source: String, msg: String, throwable: Throwable, timestamp: Long): Unit =
    at(timestamp) { logger(source).error(throwable)(msg) }
}

object Log4sLogger {
  def apply(defaultSource: String = "signals3",
            timestampMdcKey: Option[String] = Some("timestamp")): Log4sLogger =
    new Log4sLogger(defaultSource, timestampMdcKey)
}
