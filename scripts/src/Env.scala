package scripts

import java.io.{InputStream, PrintStream}
import java.nio.file.{Files, Path}

/**
	* What a script works with: the repository, the sbt it runs, and the streams it reads and prints to.
	* The scripts take all of it from here, so the self-test can call them with a repository of its own
	* and an sbt which only replays an output.
	*/
final class Env(val root: Path, val sbt: Sbt, val out: PrintStream, val err: PrintStream, val in: InputStream) {
	val mainSources: Path = root.resolve("src/main/scala")
}

object Env {
	/** The package of the library - the default home of probes and smokes. */
	val MainPackage = "io.github.makingthematrix.signals3"

	/**
		* The environment of a script started from the command line. The launchers in `scripts/` set
		* `SCRIPTS_REPO_ROOT` to the repository they sit in, unless the caller has already set it -
		* the way the self-test points a script at a sandbox.
		*/
	def system(): Env = {
		val root = sys.env.get("SCRIPTS_REPO_ROOT").filter(_.nonEmpty) match {
			case Some(dir) => Path.of(dir).toAbsolutePath.normalize
			case None      => Path.of("").toAbsolutePath
		}
		if (!Files.isDirectory(root)) Cli.die(s"Not a directory: $root (SCRIPTS_REPO_ROOT)", 2)
		new Env(root, RealSbt(root, Sbt.timeoutFromEnv()), System.out, System.err, System.in)
	}
}

object Cli {
	/** Ends the script with the given exit code - after everything printed so far is out. */
	def exit(code: Int): Nothing = {
		System.out.flush()
		System.err.flush()
		sys.exit(code)
	}

	def die(message: String, code: Int): Nothing = {
		System.err.println(message)
		exit(code)
	}

	/** The exit code of a script whose sbt did not finish in time - the one of `timeout(1)`. */
	val TimedOut = 124

	/**
		* The common part of a script after its sbt run: a run which timed out is reported as such and
		* never judged by its output - the output is cut short, so it proves nothing.
		*/
	def timedOut(res: SbtResult, task: String, env: Env): Boolean = {
		if (res.timedOut) {
			env.err.println(s"TIMEOUT: sbt timed out after ${res.limitSec} s and was killed (task: $task).")
			env.err.println(s"The limit can be changed with ${Sbt.TimeoutVar}=<seconds>.")
		}
		res.timedOut
	}
}
