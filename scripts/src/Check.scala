package scripts

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path}

/**
	* `scripts/check` - compiles the main and the test source trees and prints a compact summary:
	* pass or fail, the number of errors and warnings (ALWAYS both - an incremental sbt run re-reports
	* nothing, so see `--clean`), the first compiler error on failure, and the per-file tables.
	*/
object Check {
	val Usage: String =
		"""Usage: scripts/check [--clean] [--dump FILE]
		  |  (no options)   compile main + tests, summarize
		  |  --clean        clean first - the truthful warning count
		  |  --dump FILE    also save the full sbt output to FILE
		  |""".stripMargin

	private final case class Options(clean: Boolean = false, dump: Option[Path] = None)

	private def parse(args: List[String], o: Options = Options()): Either[String, Options] = args match {
		case Nil                      => Right(o)
		case "--clean" :: rest        => parse(rest, o.copy(clean = true))
		case "--dump" :: file :: rest => parse(rest, o.copy(dump = Some(Path.of(file))))
		case "--dump" :: Nil          => Left("Missing the file name after --dump")
		case other :: _               => Left(s"Unknown option: $other")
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
		case Right(o) =>
			val task = (if (o.clean) "clean; " else "") + "compile; Test / compile"
			val res = env.sbt.run(task)
			o.dump.foreach(file => Files.writeString(file, res.output, UTF_8))
			if (Cli.timedOut(res, task, env)) Cli.TimedOut else report(res, env)
	}

	private def report(res: SbtResult, env: Env): Int = {
		// The counts come from the header lines of the diagnostics, not from the compiler's own
		// summary: that one spells the numbers out ("three errors found").
		val (errors, warnings) = Diagnostics.all(res.lines).partition(_.isError)
		val status = if (res.failed) "FAILED" else "OK"
		env.out.println(s"compile (main + test): $status   |   ${errors.size} errors, ${warnings.size} warnings")

		// Errors and warnings are kept apart: warnings in a broken build distract from the errors,
		// and in a green build the errors are gone anyway.
		if (errors.nonEmpty) {
			if (res.failed) {
				env.out.println("first compiler error:")
				Diagnostics.firstError(res.lines).foreach(env.out.println)
			}
			env.out.println("errors per file:")
			Diagnostics.table(errors).foreach(env.out.println)
		}
		if (warnings.nonEmpty) {
			env.out.println("warnings per file:")
			Diagnostics.table(warnings).foreach(env.out.println)
		}
		if (res.failed && errors.isEmpty) {
			// sbt failed, and not on a compiler error: show what it said instead of leaving a bare FAILED
			env.out.println("sbt failed:")
			val said = if (res.errorLines.nonEmpty) res.errorLines else res.lines.takeRight(10)
			said.take(20).foreach(env.out.println)
		}
		if (res.failed) 1 else 0
	}
}
