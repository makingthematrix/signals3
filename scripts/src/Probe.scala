package scripts

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path}

/**
	* `scripts/probe` - a one-shot compile probe: takes a code snippet (from the standard input or from
	* a file), drops it into the main compile scope under the chosen package, builds, reports the
	* diagnostics of the snippet, and cleans up - whatever the result. Use it to see how a snippet
	* compiles without touching the sources, e.g. to prove that a combination of overloads is an error.
	*
	* The snippet must be a block of top-level definitions, in the braces syntax (tabs break the
	* colon syntax of Scala 3). The exit code is 0 if it compiled.
	*/
object Probe {
	val Usage: String =
		"""Usage: scripts/probe [-p <package>] [-f <file>]
		  |  (no options)    the snippet on the standard input, the root package of the library
		  |  -p <package>    put the snippet into this package
		  |  -f <file>       read the snippet from a file
		  |""".stripMargin

	private final case class Options(pkg: String = Env.MainPackage, file: Option[Path] = None)

	private def parse(args: List[String], o: Options = Options()): Either[String, Options] = args match {
		case Nil                 => Right(o)
		case "-p" :: pkg :: rest => parse(rest, o.copy(pkg = pkg))
		case "-f" :: file :: rest => parse(rest, o.copy(file = Some(Path.of(file))))
		case ("-p" | "-f") :: Nil => Left(s"Missing the value after ${args.head}")
		case other :: _          => Left(s"Unknown option: $other")
	}

	private val PackageName = "[A-Za-z_][A-Za-z0-9_]*(\\.[A-Za-z_][A-Za-z0-9_]*)*".r
	// the compiler's summary; it spells the small numbers out
	private val Summary = "(no|one|two|three|four|[0-9]+) (errors?|warnings?) found".r

	def main(args: Array[String]): Unit = Cli.exit(run(args.toList, Env.system()))

	def run(args: List[String], env: Env): Int = parse(args) match {
		case _ if args.contains("--help") || args.contains("-h") =>
			env.out.print(Usage)
			0
		case Left(error) =>
			env.err.println(error)
			env.err.print(Usage)
			1
		case Right(o) if !PackageName.matches(o.pkg) =>
			env.err.println(s"Not a package name: ${o.pkg}")
			1
		case Right(o) if o.file.exists(f => !Files.isRegularFile(f)) =>
			env.err.println(s"No such file: ${o.file.get}")
			1
		case Right(o) =>
			val snippet = o.file.fold(new String(env.in.readAllBytes(), UTF_8))(Files.readString(_, UTF_8))
			probe(o.pkg, snippet, env)
	}

	private def probe(pkg: String, snippet: String, env: Env): Int = {
		val dir = env.mainSources.resolve(pkg.replace('.', '/'))
		// the directories of a package which did not exist are ours to remove again
		val created = Iterator.iterate(dir)(_.getParent).takeWhile(d => d != null && !Files.exists(d)).toList
		Files.createDirectories(dir)
		val name = s"ProbeTmp${ProcessHandle.current().pid()}"
		val file = dir.resolve(s"$name.scala")

		def cleanup(): Unit = {
			Files.deleteIfExists(file)
			created.foreach(d => if (Files.isDirectory(d) && Files.list(d).findAny().isEmpty) Files.delete(d))
		}
		// the file must not outlive the probe, however it ends - a Ctrl-C included
		val onKill = new Thread(() => cleanup())
		Runtime.getRuntime.addShutdownHook(onKill)

		val task = "compile"
		val res =
			try {
				Files.writeString(file, s"package $pkg\n\n$snippet", UTF_8)
				env.sbt.run(task)
			} finally {
				cleanup()
				// during a shutdown the hook can't be removed any more - and does not need to be
				try Runtime.getRuntime.removeShutdownHook(onKill) catch { case _: IllegalStateException => }
			}

		if (Cli.timedOut(res, task, env)) Cli.TimedOut
		else {
			// the diagnostics of the snippet itself, each with the lines the compiler points with
			Lines.withContext(res.lines, after = 4)(l => l.contains(name) && Diagnostics.parse(l).isDefined).foreach(env.out.println)
			res.lines.flatMap(Summary.findAllIn(_)).lastOption.foreach(env.out.println)
			if (res.failed) {
				if (Diagnostics.all(res.lines).isEmpty) res.errorLines.take(20).foreach(env.out.println)
				1
			} else {
				env.out.println("[probe] compiled cleanly")
				0
			}
		}
	}
}
