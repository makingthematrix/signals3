package scripts.selftest

/**
	* The sbt outputs which are not captured but built: variations of the captured ones which would be
	* too big to keep in the repository, or which sbt prints only in an interactive terminal.
	*/
object Fixtures {
	private val Esc = "\u001b"

	/** The part of a captured sbt output before the first line of the given prefix - the sbt banner. */
	private def banner(captured: String, firstLinePrefix: String): String =
		captured.linesIterator.takeWhile(!_.startsWith(firstLinePrefix)).mkString("", "\n", "\n")

	/**
		* A failed compilation with many errors: for every `(file, count)` the compiler reports `count`
		* errors in `file`, each with the explanation the `-explain` option adds. With a hundred errors
		* the output is well over the 64 KB of a pipe buffer.
		*/
	def manyErrors(captured: String, perFile: List[(file: String, count: Int)]): String = {
		val sb = new StringBuilder(banner(captured, "[error]"))
		for ((file, count) <- perFile; i <- 1 to count) {
			val path = s"@ROOT@/src/main/scala/io/github/makingthematrix/signals3/$file"
			sb ++= s"[error] -- [E008] Not Found Error: $path:${i + 4}:4 \n"
			sb ++= s"[error] ${i + 4} |\t\ta.noSuchMethod$i(42)\n"
			sb ++= "[error]   |\t\t^^^^^^^^^^^^^^^^\n"
			sb ++= s"[error]   |value noSuchMethod$i is not a member of io.github.makingthematrix.signals3.actors.ActorImpl[String, Int]\n"
			sb ++= "[error]   |-----------------------------------------------------------------------------\n"
			sb ++= "[error]   | Explanation (enabled by `-explain`)\n"
			sb ++= "[error]   |- - - - - - - - - - - - - - - - - - - - - - - - - - - - - - - - - - - - - - -\n"
			for (_ <- 1 to 8)
				sb ++= "[error]   | Each identifier in Scala needs a matching declaration. There are two kinds of identifiers.\n"
			sb ++= "[error]    -----------------------------------------------------------------------------\n"
		}
		val total = perFile.map(_.count).sum
		sb ++= s"[error] $total errors found\n"
		sb ++= "[error] (Compile / compileIncremental) Compilation failed\n"
		sb ++= "[error] Total time: 2 s, completed 5 Dec 2026, 13:30:01\n"
		sb.result()
	}

	/**
		* A test run in which one test failed `times` times over: the block of a failing test of the
		* captured output (the `==> X` line and the two lines of its context), repeated.
		*/
	def manyTestFailures(captured: String, times: Int): String = {
		val lines = captured.linesIterator.toVector
		val at = lines.indexWhere(_.contains("==> X"))
		val block = lines.slice(at, at + 3)
		(lines.take(at) ++ Vector.fill(times)(block).flatten ++ lines.drop(at)).mkString("", "\n", "\n")
	}

	/** A smoke run which printed `extraLines` lines of diagnostics between its first check and its verdict. */
	def chattySmoke(captured: String, extraLines: Int): String = {
		val lines = captured.linesIterator.toVector
		val at = lines.indexWhere(_.contains("PASS ")) + 1
		val chatter = Vector.tabulate(extraLines)(i => s"[info] diagnostics of the library, line $i: an event was published and dispatched")
		(lines.take(at) ++ chatter ++ lines.drop(at)).mkString("", "\n", "\n")
	}

	/**
		* The same output the way an interactive sbt paints it: the level tags in color, and a progress
		* line in front of every line, overwritten with a carriage return.
		*/
	def paintedWithProgress(captured: String): String =
		captured.linesIterator.map { line =>
			val painted = line
				.replace("[error]", s"[$Esc[31merror$Esc[0m]")
				.replace("[warn]", s"[$Esc[33mwarn$Esc[0m]")
				.replace("[info]", s"[$Esc[0m${Esc}[0minfo$Esc[0m]")
			s"  | => root / Compile / compileIncremental 1s\r$painted"
		}.mkString("", "\n", "\n")
}
