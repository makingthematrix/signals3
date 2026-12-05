package scripts

import java.nio.file.{Files, Path}
import scala.jdk.CollectionConverters.*

/**
	* `scripts/smoke` - runs a smoke-test object created with `scripts/mk-smoke` (or any temporary main
	* object written into the main tree): compiles and runs it with `runMain`, prints the lines of its
	* harness (PASS/FAIL/SMOKE) and the errors, and then DELETES the smoke file - but only after the main
	* actually ran. A compile failure keeps the file, so a typo does not cost the whole smoke: fix it and
	* run the script again.
	*/
object Smoke {
	val Usage: String =
		"""Usage: scripts/smoke [-k] [-v] <Name>
		  |  -k   keep the smoke file instead of deleting it (for debugging)
		  |  -v   print the full sbt output instead of only the PASS/FAIL/SMOKE and the error lines -
		  |       the way to see the println diagnostics of the library
		  |""".stripMargin

	private final case class Options(keep: Boolean = false, verbose: Boolean = false, name: Option[String] = None)

	private def parse(args: List[String], o: Options = Options()): Either[String, Options] = args match {
		case Nil                               => Right(o)
		case "-k" :: rest                      => parse(rest, o.copy(keep = true))
		case "-v" :: rest                      => parse(rest, o.copy(verbose = true))
		case opt :: _ if opt.startsWith("-")   => Left(s"Unknown option: $opt")
		case name :: _                         => Right(o.copy(name = Some(name)))
	}

	def main(args: Array[String]): Unit = Cli.exit(run(args.toList, Env.system()))

	def run(args: List[String], env: Env): Int = parse(args) match {
		case _ if args.contains("--help") || args.contains("-h") =>
			env.out.print(Usage)
			0
		case Left(error) =>
			env.err.println(error)
			env.err.print(Usage)
			1
		case Right(Options(_, _, None)) =>
			env.err.print(Usage)
			1
		case Right(Options(keep, verbose, Some(name))) =>
			find(name, env) match {
				case None =>
					env.err.println(s"No $name.scala found under src/main/scala")
					1
				case Some(file) => smoke(file, keep, verbose, env)
			}
	}

	private def find(name: String, env: Env): Option[Path] =
		if (!Files.isDirectory(env.mainSources)) None
		else Files.walk(env.mainSources).iterator().asScala
			.filter(p => Files.isRegularFile(p) && p.getFileName.toString == s"$name.scala")
			.toList.sortBy(_.toString).headOption

	/** The fully qualified name of the object in the file - derived from where the file sits. */
	def mainClass(mainSources: Path, file: Path): String = {
		val name = file.getFileName.toString.stripSuffix(".scala")
		val pkg = mainSources.relativize(file.getParent).iterator().asScala.map(_.toString).filter(_.nonEmpty).mkString(".")
		if (pkg.isEmpty) name else s"$pkg.$name"
	}

	// sbt announces the main it starts: "[info] running (fork) a.b.Main" - before that line nothing ran
	private val Running = """^\[info\] running (\(fork\) )?\S""".r

	/**
		* Did the main of the smoke actually run? The announcement of sbt says it was started - unless
		* the JVM then could not find the class, which happens when the package of the file does not
		* match its directory. Without the announcement, a line of the harness is taken as the proof.
		*/
	def ran(res: SbtResult): Boolean = {
		val started = res.lines.exists(l => Running.findFirstIn(l).isDefined) || res.lines.exists(isHarnessLine)
		started && !res.output.contains("Could not find or load main class")
	}

	private def isHarnessLine(line: String): Boolean = {
		val text = line.stripPrefix("[info] ")
		text.startsWith("PASS ") || text.startsWith("FAIL ") || text.startsWith("SMOKE")
	}

	private def smoke(file: Path, keep: Boolean, verbose: Boolean, env: Env): Int = {
		val task = s"runMain ${mainClass(env.mainSources, file)}"
		val res = env.sbt.run(task)

		if (Cli.timedOut(res, task, env)) {
			env.err.println(s"Nobody knows how far the smoke got - kept $file")
			Cli.TimedOut
		} else {
			// The smoke is deleted (unless -k) only if it actually ran. A compile failure leaves
			// the file for fixing.
			val didRun = ran(res)
			if (!didRun) env.err.println(s"The smoke did not run (compile failure or sbt error) - kept $file")

			if (verbose) res.lines.foreach(env.out.println)
			else res.lines.filter(l => isHarnessLine(l) || l.startsWith("[error]")).foreach(env.out.println)

			if (didRun && !keep) Files.deleteIfExists(file)
			if (didRun && res.lines.exists(_.stripPrefix("[info] ").startsWith("SMOKE OK")) && res.exit.contains(0)) 0 else 1
		}
	}
}
