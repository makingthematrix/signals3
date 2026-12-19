package io.github.makingthematrix.signals3.log4s

import ch.qos.logback.classic.{Level, Logger => LogbackLogger}
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import io.github.makingthematrix.signals3.Logger
import munit.FunSuite
import org.slf4j.{LoggerFactory, MDC => Slf4jMDC}

import java.util.concurrent.ConcurrentLinkedQueue
import scala.jdk.CollectionConverters.*

/**
 * Unit tests for [[Log4sLogger]] against a real SLF4J backend (logback, test scope): the source
 * becomes the logger category, the levels and the throwable map through, and the timestamp
 * travels in the MDC for the duration of the call.
 */
class Log4sLoggerSpec extends FunSuite {

  // 2025-06-15T13:45:21.123Z
  private val ts = 1750002321123L

  /** A list appender which also snapshots the slf4j MDC at append time. The append runs
    * synchronously inside the log call, so this observes the MDC exactly as the backend sees
    * it - logback's own event MDC snapshot timing is not relied on.
    */
  private class CapturingAppender extends ListAppender[ILoggingEvent] {
    val mdcTimestampAtAppend = new ConcurrentLinkedQueue[Option[String]]()
    override def append(event: ILoggingEvent): Unit = {
      mdcTimestampAtAppend.add(Option(Slf4jMDC.get("timestamp")))
      super.append(event)
    }
  }

  private def attach(category: String): (LogbackLogger, CapturingAppender) = {
    val logger = LoggerFactory.getLogger(category).asInstanceOf[LogbackLogger]
    val appender = new CapturingAppender
    appender.start()
    logger.addAppender(appender)
    (logger, appender)
  }

  private def detach(logger: LogbackLogger, appender: CapturingAppender): Unit = {
    logger.detachAppender(appender)
    appender.stop()
  }

  test("the source becomes the logger category, and the levels and messages map through") {
    val (logger, appender) = attach("spec-category")
    try {
      val backend = Log4sLogger()
      backend.debug("spec-category", "a debug message", ts)
      backend.info("spec-category", "an info message", ts)
      backend.warn("spec-category", "a warn message", ts)
      backend.error("spec-category", "an error message", ts)

      val events = appender.list.asScala.toList
      assertEquals(events.map(_.getLoggerName).distinct, List("spec-category"))
      assertEquals(events.map(_.getLevel), List(Level.DEBUG, Level.INFO, Level.WARN, Level.ERROR))
      assertEquals(events.map(_.getFormattedMessage),
        List("a debug message", "an info message", "a warn message", "an error message"))
    } finally detach(logger, appender)
  }

  test("an empty source falls back to the default category") {
    val (logger, appender) = attach("spec-default")
    try {
      Log4sLogger(defaultSource = "spec-default").info("", "hello", ts)
      assertEquals(appender.list.asScala.toList.map(_.getLoggerName), List("spec-default"))
    } finally detach(logger, appender)
  }

  test("the timestamp travels in the MDC during the call, and the previous value is restored after it") {
    val (logger, appender) = attach("spec-mdc")
    try {
      Slf4jMDC.put("timestamp", "outer")
      Log4sLogger().info("spec-mdc", "hello", ts)
      assertEquals(appender.mdcTimestampAtAppend.asScala.toList, List(Some(ts.toString)))
      assertEquals(Slf4jMDC.get("timestamp"), "outer")
    } finally {
      Slf4jMDC.remove("timestamp")
      detach(logger, appender)
    }
  }

  test("the timestamp mapping can be disabled") {
    val (logger, appender) = attach("spec-nomdc")
    try {
      Log4sLogger(timestampMdcKey = None).info("spec-nomdc", "hello", ts)
      assertEquals(appender.mdcTimestampAtAppend.asScala.toList, List(None))
    } finally detach(logger, appender)
  }

  test("the trace level maps through when the backend enables it") {
    val (logger, appender) = attach("spec-trace")
    try {
      logger.setLevel(Level.TRACE) // the default root level is DEBUG, which filters trace out
      Log4sLogger().trace("spec-trace", "a trace message", ts)
      val events = appender.list.asScala.toList
      assertEquals(events.map(_.getLevel), List(Level.TRACE))
      assertEquals(events.map(_.getFormattedMessage), List("a trace message"))
    } finally {
      logger.setLevel(null) // inherit the root level again
      detach(logger, appender)
    }
  }

  test("a throwable goes to the backend with the error report") {
    val (logger, appender) = attach("spec-throwable")
    try {
      Log4sLogger().error("spec-throwable", "failed", new RuntimeException("boom"), ts)
      val event = appender.list.asScala.toList.head
      assertEquals(event.getLevel, Level.ERROR)
      assertEquals(event.getFormattedMessage, "failed")
      assert(event.getThrowableProxy != null, "the throwable did not reach the backend")
      assertEquals(event.getThrowableProxy.getMessage, "boom")
    } finally detach(logger, appender)
  }

  test("the backend plugs into the signals3 Logger with one set call") {
    val (logger, appender) = attach("spec-plug")
    try {
      Logger.set(Log4sLogger())
      Logger.info("spec-plug", "via the object helpers")
      assertEquals(appender.list.asScala.toList.map(_.getFormattedMessage), List("via the object helpers"))
    } finally {
      Logger.reset()
      detach(logger, appender)
    }
  }
}
