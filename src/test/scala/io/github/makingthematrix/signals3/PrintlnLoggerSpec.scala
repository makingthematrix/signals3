package io.github.makingthematrix.signals3

import java.time.format.DateTimeFormatter
import java.time.{Instant, ZoneId, ZonedDateTime}
import munit.FunSuite

/**
 * Unit tests for [[PrintlnLogger]]: the rendering of the message source and of the message timestamp
 * - as raw epoch millis by default, or formatted with the given date-time format - in the final printed
 * string.
 * The logger is exercised through a subclass which captures the output of [[BaseLogger]]'s `print`,
 * so nothing depends on `System.out`; the JVM-global [[Logger]] instance is not touched either.
 */
class PrintlnLoggerSpec extends FunSuite {

	private val utc = ZoneId.of("UTC")
	// 2025-06-15 13:45:21.123456 UTC - the nanos are truncated to millis by Instant
	private val ts = ZonedDateTime.of(2025, 6, 15, 13, 45, 21, 123456000, utc).toInstant.toEpochMilli

	/** A [[PrintlnLogger]] which collects what would be printed, instead of writing to stdout. */
	private class CapturingPrintlnLogger(dateTimeFormat: Option[DateTimeFormatter] = None, zoneId: ZoneId = ZoneId.systemDefault())
		extends PrintlnLogger(dateTimeFormat, zoneId) {
		private val buf = new StringBuilder
		override def print(msg: String): Unit = { buf ++= msg }
		def output: String = buf.result()
	}

	test("without a date-time format the timestamp is printed as raw epoch millis") {
		val logger = new CapturingPrintlnLogger()
		logger.info("test-source", "hello", ts)
		assertEquals(logger.output, s"[$ts] INFO: test-source: hello\n")
	}

	test("an empty source is rendered without a source part") {
		val logger = new CapturingPrintlnLogger()
		logger.info("", "hello", ts)
		assertEquals(logger.output, s"[$ts] INFO: hello\n")
	}

	test("the trace level is rendered like the others") {
		val logger = new CapturingPrintlnLogger()
		logger.trace("test-source", "hello", ts)
		assertEquals(logger.output, s"[$ts] TRACE: test-source: hello\n")
	}

	test("the full format renders date, time, millis and zone") {
		val logger = new CapturingPrintlnLogger(Some(PrintlnLogger.fullFormat), utc)
		logger.info("test-source", "hello", ts)
		assertEquals(logger.output, "[2025-06-15 13:45:21.123 [UTC]] INFO: test-source: hello\n")
	}

	test("the short format renders only time with millis") {
		val logger = new CapturingPrintlnLogger(Some(PrintlnLogger.shortFormat), utc)
		logger.warn("test-source", "hello", ts)
		assertEquals(logger.output, "[13:45:21.123] WARN: test-source: hello\n")
	}

	test("a custom pattern can be given directly, interpreted in the system default zone") {
		val logger = new CapturingPrintlnLogger(Some(DateTimeFormatter.ofPattern("yyyy-MM-dd")))
		logger.debug("test-source", "hello", ts)
		val expectedDate = DateTimeFormatter.ofPattern("yyyy-MM-dd").format(Instant.ofEpochMilli(ts).atZone(ZoneId.systemDefault()))
		assertEquals(logger.output, s"[$expectedDate] DEBUG: test-source: hello\n")
	}

	test("an invalid pattern fails the construction of the logger, not a later logging call") {
		intercept[IllegalArgumentException](PrintlnLogger("not a pattern: qqq"))
	}

	test("the formatted timestamp is also attached to error reports with stack traces") {
		val logger = new CapturingPrintlnLogger(Some(PrintlnLogger.fullFormat), utc)
		logger.error("test-source", "hello", new RuntimeException("boom"), ts)
		val out = logger.output
		assert(out.startsWith("[2025-06-15 13:45:21.123 [UTC]] ERROR: test-source: hello, boom\n"))
		assert(out.contains("RuntimeException"))
	}
}
