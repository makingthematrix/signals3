package scripts

import java.nio.file.{Files, Path}

/**
	* `tools/ab` - runs the given test suites twice: once on the current working tree, once on a git
	* reference of the same repository, checked out in a throwaway git worktree - and reports both
	* verdicts. The way to prove a change without hand-swapping files: `tools/ab <ref> <Suites>`
	* should show the ref failing and the current tree passing.
	*
	* The worktree lives in the system temporary directory and is removed after the run, whatever the
	* outcome. Its sbt build is cold - no `target/` is shared - so the run on the reference recompiles
	* everything and takes longer than a run on the current tree.
	*/
object Ab {
	val Usage: String =
		"""Usage: tools/ab [--seq] [--test PATTERN] [--all] <git-ref> <SuiteName...>
		  |  <git-ref>   the reference to compare against: a commit, a branch, HEAD~1, ...
		  |  <SuiteName> the suites to run on both trees, or patterns, as for tools/testsuite
		  |  --all       run the full suite on both trees (instead of naming suites)
		  |  --seq       run the suites one after another, on both trees
		  |  --test      run only the matching test names, on both trees
		  |""".stripMargin

	def main(args: Array[String]): Unit = Cli.exit(run(args.toList, Env.system()))

	private final case class Options(all: Boolean = false, seq: Boolean = false, test: Option[String] = None,
	                                 ref: Option[String] = None, suites: List[String] = Nil)

	private def parse(args: List[String], o: Options = Options()): Either[String, Options] = args match {
		case Nil if o.ref.isEmpty => Left("Specify the git reference to compare against")
		case Nil if o.all && o.suites.nonEmpty => Left("Use --all or suite names, not both")
		case Nil if !o.all && o.suites.isEmpty => Left("Specify --all or at least one suite name")
		case Nil => Right(o)
		case "--all" :: _ if o.ref.nonEmpty => Left("Specify --all before the git reference")
		case "--all" :: rest => parse(rest, o.copy(all = true))
		case "--seq" :: rest => parse(rest, o.copy(seq = true))
		case "--test" :: _ if o.test.nonEmpty => Left("Specify --test only once")
		case "--test" :: pattern :: rest if pattern.trim.nonEmpty && !pattern.startsWith("--") =>
			parse(rest, o.copy(test = Some(pattern)))
		case "--test" :: _ => Left("Missing the pattern after --test")
		case opt :: _ if opt.startsWith("-") => Left(s"Unknown option: $opt - ab prints both reports in full, there is no --dump")
		case ref :: rest if o.ref.isEmpty => parse(rest, o.copy(ref = Some(ref)))
		case suite :: rest => parse(rest, o.copy(suites = suite :: o.suites))
	}

	def run(args: List[String], env: Env): Int =
		if (args.contains("--help") || args.contains("-h")) {
			env.out.print(Usage)
			0
		} else parse(args) match {
			case Left(error) =>
				env.err.println(error)
				env.err.print(Usage)
				1
			case Right(o) => compare(o, env)
		}

	private def compare(o: Options, env: Env): Int = {
		val ref = o.ref.get
		val testsuiteArgs =
			(if (o.all) List("--all") else o.suites.reverse) ++
				(if (o.seq) List("--seq") else Nil) ++
				o.test.fold(List.empty[String])(p => List("--test", p))
		Git.run(List("rev-parse", "--verify", "--quiet", ref), cwd = Some(env.root)) match {
			case Git.Result(0, _) =>
				withWorktree(ref, env) { worktree =>
					val workEnv = new Env(worktree, RealSbt(worktree, Sbt.timeoutFromEnv()), env.out, env.err, env.in)
					env.out.println(s"=== the current working tree ===")
					val here = TestSuite.run(testsuiteArgs, env)
					env.out.println()
					env.out.println(s"=== $ref (in a throwaway worktree) ===")
					val there = TestSuite.run(testsuiteArgs, workEnv)
					env.out.println()
					env.out.println(s"ab: the current tree ${verdict(here)}, $ref ${verdict(there)}")
					if (here == Cli.TimedOut || there == Cli.TimedOut) Cli.TimedOut
					else if (here == 0 && there == 0) 0 else 1
				}
			case failed =>
				env.err.println(s"Unknown git reference: $ref (${failed.out.trim})")
				1
		}
	}

	private def verdict(code: Int): String = code match {
		case 0            => "PASSED"
		case Cli.TimedOut => "TIMED OUT"
		case _            => "FAILED"
	}

	/** Runs `body` with a throwaway worktree of `ref`, and removes the worktree after it. */
	private def withWorktree(ref: String, env: Env)(body: Path => Int): Int = {
		val temp = Files.createTempDirectory("scripts-ab-")
		val dir = temp.resolve("worktree")
		Git.run(List("worktree", "add", "--detach", dir.toString, ref), cwd = Some(env.root)) match {
			case Git.Result(0, _) =>
				try body(dir)
				finally {
					Git.run(List("worktree", "remove", "--force", dir.toString), cwd = Some(env.root)) match {
						case Git.Result(0, _) => ()
						case failed =>
							Git.run(List("worktree", "prune"), cwd = Some(env.root))
							env.err.println(s"could not remove the worktree $dir: ${failed.out.trim}")
							env.err.println(s"remove it with: git worktree remove --force $dir")
					}
					// the worktree is gone; what remains is the empty temporary directory of this run
					Files.deleteIfExists(temp)
				}
			case failed =>
				Files.deleteIfExists(temp)
				env.err.println(s"could not create the worktree of $ref: ${failed.out.trim}")
				1
		}
	}
}
