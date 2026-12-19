package scripts

import java.io.IOException
import java.nio.file.{Files, Path}

/**
	* `tools/testsuite` - runs `sbt test` or selected suites with `sbt testOnly` and prints a compact report: the
	* result line of every suite, the failing tests with their report blocks - the location of the assertion,
	* its source context, and for a comparison failure the expected and the obtained value with their diff
	* (the stack-trace frames are dropped; at most MaxReportedFailing blocks are printed, the rest counted) -
	* and the final verdict. Exits non-zero if a test failed - or if the tests did not get to run at all.
	*
	* `--seq` runs the suites one after another. By default sbt runs the test classes in parallel threads
	* of one JVM, and as the tests share one global `Behaviors` registry, a registration or a
	* registry-wide reset in one suite can interfere with a suite which is mid-run at the same time (the
	* symptom is a mid-test `InvalidIdException` for an id the test has just registered). `--seq` takes
	* that variable off the table when comparing runs or debugging such a failure - at the cost of time.
	*
	* NOTE: munit's output-mode flags (like `-o fail`) must not be passed through here - they silently
	* make every suite report 0 tests.
	*/
object TestSuite {
	val Usage: String =
		"""Usage: tools/testsuite [--seq] [--dump FILE] (--all | <SuiteName>... [--test PATTERN])
		  |  --test PATTERN  run matching test names in the selected suites (* is a wildcard); fail if none run
		  |  --all         run the full suite with sbt test instead of testOnly
		  |  --dump FILE   save the full normalized sbt output to FILE
		  |  <SuiteName>   a fully qualified suite name, or a pattern like 'io.github.makingthematrix.signals3.actors.*'
		  |  --seq         run the suites one after another instead of in parallel
		  |""".stripMargin

	def main(args: Array[String]): Unit = Cli.exit(run(args.toList, Env.system()))

	private final case class Options(all: Boolean = false, seq: Boolean = false, dump: Option[Path] = None,
	                                 suites: List[String] = Nil, test: Option[String] = None)

	private def parse(args: List[String], o: Options = Options()): Either[String, Options] = args match {
		case Nil if o.all && o.test.nonEmpty => Left("Use --test with suite names, not --all")
		case Nil if o.all && o.suites.nonEmpty => Left("Use --all or suite names, not both")
		case Nil if !o.all && o.suites.isEmpty => Left("Specify --all or at least one suite name")
		case Nil => Right(o)
		case "--all" :: rest => parse(rest, o.copy(all = true))
		case "--seq" :: rest => parse(rest, o.copy(seq = true))
		case "--dump" :: file :: rest if file.nonEmpty && !file.startsWith("-") => parse(rest, o.copy(dump = Some(Path.of(file))))
		case "--dump" :: _ => Left("Missing the file name after --dump")
		case "--test" :: _ if o.test.nonEmpty => Left("Specify --test only once")
		case "--test" :: pattern :: rest if pattern.trim.nonEmpty && !pattern.startsWith("--") =>
			if (pattern.exists(_.isControl)) Left("Test patterns cannot contain control characters")
			else parse(rest, o.copy(test = Some(pattern)))
		case "--test" :: _ => Left("Missing the pattern after --test")
		case opt :: _ if opt.startsWith("-") => Left(s"Unknown option: $opt")
		case suite :: rest => parse(rest, o.copy(suites = suite :: o.suites))
	}

	def run(args: List[String], env: Env): Int = {
		if (args.contains("--help") || args.contains("-h")) {
			env.out.print(Usage)
			0
		} else parse(args) match {
			case Left(error) =>
				env.err.println(error)
				env.err.print(Usage)
				1
			case Right(o) =>
				val selection = if (o.all) "test" else s"testOnly ${o.suites.reverse.mkString(" ")}"
				val filter = o.test.fold("") { pattern =>
					val quoted = pattern.replace("\\", "\\\\").replace("\"", "\\\"")
					s" -- --test-only \"*.$quoted\""
				}
				val task = (if (o.seq) "set Test / parallelExecution := false; " else "") + selection + filter
				val res = env.sbt.run(task)
				val verdict = if (Cli.timedOut(res, task, env)) Cli.TimedOut else report(res, env, o.test)
				try {
					o.dump.foreach(file => Files.writeString(file, res.output))
					verdict
				} catch {
					case e: IOException =>
						env.err.println(s"Could not write --dump file: ${e.getMessage}")
						if (verdict == 0) 1 else verdict
				}
		}
	}

	private val SuiteResult = "Test run .*(finished:|aborted)".r
	private val Verdict = """Passed: Total|Failed: Total|\[error\] Failed tests|No tests to run""".r

	private val TestsPassed = """\[info\] Passed: Total \d+, Failed 0, Errors 0, Passed [1-9]\d*(?:,.*)?""".r

	/** The failing-test report blocks printed at most; beyond that they are only counted. */
	private val MaxReportedFailing = 30

	/** A line which ends the report block of a failing test: the next line of munit's terminal
		* report, or a log line of sbt.
		*/
	private def blockEnd(line: String): Boolean =
		line.startsWith("==> ") || line.startsWith("Test run ") || line.contains(": finished") ||
			line.startsWith("[info]") || line.startsWith("[error]") || line.startsWith("[warn]")

	/** A stack-trace frame of the exception munit prints under the assertion - or its "... N more". */
	private val StackFrame = """\s+at .*\([^)]*:\d+\)$""".r
	private val MoreFrames = """\s*\.\.\. \d+ more$""".r

	/**
		* The report block of every failing test: its `==> X` line and the lines after it up to the
		* next block. What survives in a block is what a person reading the report needs: the source
		* excerpt of the assertion, the failure message, and the expected/obtained values with their
		* diff - everything except the stack-trace frames.
		*/
	private def failingBlocks(lines: Vector[String]): Vector[Vector[String]] = {
		@annotation.tailrec
		def go(i: Int, acc: Vector[Vector[String]]): Vector[Vector[String]] =
			if (i >= lines.length) acc.reverse
			else if (!lines(i).startsWith("==> X")) go(i + 1, acc)
			else {
				val stop = lines.indexWhere(blockEnd, i + 1)
				val end = if (stop < 0) lines.length else stop
				val body = lines.slice(i + 1, end).filterNot(l => StackFrame.matches(l) || MoreFrames.matches(l))
				go(end, (lines(i) +: body) +: acc)
			}
		go(0, Vector.empty)
	}

	private def report(res: SbtResult, env: Env, filter: Option[String]): Int = {
		res.lines.filter(SuiteResult.findFirstIn(_).isDefined).foreach(env.out.println)
		env.out.println()

		val blocks = failingBlocks(res.lines)
		if (blocks.nonEmpty) {
			env.out.println("failing tests:")
			blocks.take(MaxReportedFailing).foreach { block =>
				block.foreach(env.out.println)
				env.out.println()
			}
			val unreported = blocks.size - MaxReportedFailing
			if (unreported > 0) env.out.println(s"... and $unreported more failing tests - run with --dump FILE to see them all")
			env.out.println()
		}
		res.lines.filter(Verdict.findFirstIn(_).isDefined).foreach(env.out.println)

		if (res.output.contains("Tests unsuccessful")) 1
		else if (res.failed) {
			// no test failed, and yet sbt did: the tests did not compile, or sbt did not get that far
			env.out.println("sbt failed before the tests could run:")
			val said = if (res.errorLines.nonEmpty) res.errorLines else res.lines.takeRight(10)
			said.take(60).foreach(env.out.println)
			1
		} else filter match {
			case Some(pattern) if !res.lines.exists(TestsPassed.matches) =>
				env.err.println(s"No tests ran for --test '$pattern' in the selected suites.")
				1
			case _ => 0
		}
	}
}
