package scripts

import java.io.IOException
import java.nio.charset.StandardCharsets.UTF_8

/**
	* `scripts/git-guard` - a safety gate around the git commands which can destroy work that is not
	* ours: `stash pop/apply/clear/drop`, `reset --hard`, `clean` with the force flag, and
	* `checkout`/`restore` with `--`. All of them can discard uncommitted changes, and the stash
	* operations can act on stashes left by someone else. For those the script first prints the state
	* which is about to be affected (the stash list and the number of dirty files) and refuses to run
	* unless it is given `--i-know`. Everything else goes straight to git.
	*/
object GitGuard {
	val Usage: String =
		"""Usage: scripts/git-guard [--i-know] <git args...>
		  |  --i-know   run the command even if it can discard uncommitted work
		  |""".stripMargin

	/** The exit code of a refusal. */
	val Refused = 2

	/**
		* Can `git <command> <args>` discard uncommitted work, or touch a stash?
		*
		* The arguments are looked at one by one, as git gets them - not as one string: `clean -df` has
		* the force flag though it does not contain "-f", and `checkout -- file` has the `--` though it
		* is not the whole command line.
		*/
	def isDangerous(command: String, args: List[String]): Boolean = {
		val options = args.takeWhile(_ != "--") // what follows a "--" are paths, whatever they look like
		command match {
			case "stash"                => args.headOption.exists(Set("pop", "apply", "clear", "drop"))
			// push, list, show and a bare `stash` are their own question, not this gate's
			case "clean"                => options.exists(a => a == "--force" || isShortOptionWith(a, 'f'))
			case "reset"                => options.contains("--hard")
			case "checkout" | "restore" => args.contains("--")
			case _                      => false
		}
	}

	private def isShortOptionWith(arg: String, flag: Char): Boolean =
		arg.startsWith("-") && !arg.startsWith("--") && arg.contains(flag)

	def main(args: Array[String]): Unit = Cli.exit(run(args.toList, Env.system()))

	def run(args: List[String], env: Env): Int = {
		val (iKnow, gitArgs) = args match {
			case "--i-know" :: rest => (true, rest)
			case _                  => (false, args)
		}
		gitArgs match {
			case Nil =>
				env.err.print(Usage)
				1
			case command :: rest if isDangerous(command, rest) && !iKnow =>
				refuse(command, rest, env)
				Refused
			case _ =>
				env.out.flush()
				env.err.flush()
				git(gitArgs, inherit = true).exit
		}
	}

	private def refuse(command: String, args: List[String], env: Env): Unit = {
		val line = (command :: args).mkString(" ")
		env.out.println(s"REFUSED: 'git $line' can discard uncommitted work or act on someone else's stash.")
		env.out.println()
		def lines(args: String*): List[String] = {
			val res = git(args.toList)
			if (res.exit == 0) res.out.linesIterator.filter(_.nonEmpty).toList else Nil
		}
		val stashes = lines("stash", "list")
		if (stashes.nonEmpty) {
			env.out.println("STASHES IN THIS REPOSITORY (not necessarily yours to touch):")
			stashes.foreach(env.out.println)
		} else env.out.println("stash list: (empty)")
		env.out.println()
		env.out.println(s"dirty files in the working tree: ${lines("status", "--short").size}")
		env.out.println()
		env.out.println(s"Check the state above. To run the command anyway: scripts/git-guard --i-know $line")
	}

	private final case class GitResult(exit: Int, out: String)

	// git runs in the current directory - the guard is a wrapper, it works wherever git would
	private def git(args: List[String], inherit: Boolean = false): GitResult =
		try {
			val pb = new ProcessBuilder(("git" :: args)*)
			if (inherit) pb.inheritIO() else pb.redirectErrorStream(true)
			val p = pb.start()
			val out = if (inherit) "" else new String(p.getInputStream.readAllBytes(), UTF_8)
			GitResult(p.waitFor(), out)
		} catch {
			case e: IOException => GitResult(127, s"could not start git: ${e.getMessage}")
		}
}
