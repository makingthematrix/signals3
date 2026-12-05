package scripts

/**
	* `scripts/spec` - runs the given test suites with `sbt testOnly` and prints a compact report: the
	* result line of every suite, the failing tests with the locations of their assertions (and a couple
	* of lines of context each), and the final verdict. Exits non-zero if a test failed - or if the
	* tests did not get to run at all.
	*
	* `--seq` runs the suites one after another. By default sbt runs the test classes in parallel threads
	* of one JVM, and as the tests share one global `Behaviors` registry, a registration or a
	* registry-wide reset in one suite can interfere with a suite which is mid-run at the same time (the
	* symptom is a mid-test `InvalidIdException` for an id the test has just registered). `--seq` takes
	* that variable off the table when comparing runs or debugging such a failure - at the cost of time.
	*
	* NOTE: munit's output-mode flags (like `-o fail`) must not be passed through here - they silently
	* make every suite report 0 tests. Plain `testOnly` only.
	*/
object Spec {
	val Usage: String =
		"""Usage: scripts/spec [--seq] <SuiteName>...
		  |  <SuiteName>   a fully qualified suite name, or a pattern like 'io.github.makingthematrix.signals3.actors.*'
		  |  --seq         run the suites one after another instead of in parallel
		  |""".stripMargin

	def main(args: Array[String]): Unit = Cli.exit(run(args.toList, Env.system()))

	def run(args: List[String], env: Env): Int = {
		val (seq, suites) = args match {
			case "--seq" :: rest => (true, rest)
			case _               => (false, args)
		}
		if (args.contains("--help") || args.contains("-h")) {
			env.out.print(Usage)
			0
		} else if (suites.isEmpty) {
			env.err.print(Usage)
			1
		} else {
			val task = (if (seq) "set Test / parallelExecution := false; " else "") + s"testOnly ${suites.mkString(" ")}"
			val res = env.sbt.run(task)
			if (Cli.timedOut(res, task, env)) Cli.TimedOut else report(res, env)
		}
	}

	private val SuiteResult = "Test run .*(finished:|aborted)".r
	private val Verdict = """Passed: Total|Failed: Total|\[error\] Failed tests|No tests to run""".r

	private def report(res: SbtResult, env: Env): Int = {
		res.lines.filter(SuiteResult.findFirstIn(_).isDefined).foreach(env.out.println)
		env.out.println()

		val failing = Lines.withContext(res.lines, after = 2)(_.startsWith("==> X"))
		if (failing.nonEmpty) {
			env.out.println("failing tests:")
			failing.foreach(env.out.println)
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
		} else 0
	}
}
