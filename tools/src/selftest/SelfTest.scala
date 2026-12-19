package scripts.selftest

import java.nio.file.Path
import java.util.concurrent.Executors
import scala.concurrent.duration.Duration
import scala.concurrent.{Await, ExecutionContext, Future}

/**
	* The regression harness of the scripts - `tools/self-test`.
	*
	* It exists because each script encodes lessons which are invisible until they break: sbt prefixes
	* its output with "[info]", it spells small numbers out ("one error found"), munit paints its output
	* even when sbt is told not to, a temporary file must be cleaned up even when a run fails, and a
	* refusal of git-guard must never run the dangerous command after all. Whenever a script changes,
	* run this to re-check the whole toolbox: the exit codes, the output markers, and the files left
	* behind.
	*/
object SelfTest {
	private val Usage =
		"""Usage: tools/self-test [options] [case...]
		  |
		  |Without case names it runs everything: the cases which run the scripts in sandboxes with a fake
		  |sbt (seconds), and then the cases which run the real sbt in the repository (minutes).
		  |
		  |  --fast            only the cases which do not run the real sbt
		  |  --e2e             only the cases which run the real sbt
		  |  --list            print the names of the cases and exit
		  |  --force           run the real-sbt cases even if src/ has uncommitted changes
		  |  --jobs N          how many sandbox cases run at the same time (default: 4)
		  |  --skip a,b        leave the named cases out
		  |  --keep            keep the sandboxes, for debugging
		  |  --scripts DIR     the tools under test (default: the tools directory; historical option name)
		  |  --root DIR        the repository of the real-sbt cases (default: the one of the tools)
		  |  --copy-scripts    copy the tools and their project into every sandbox, without
		  |                    SCRIPTS_REPO_ROOT - for tools which find the repository by location
		  |""".stripMargin

	private final case class Options(fast: Boolean = false,
	                                 e2e: Boolean = false,
	                                 list: Boolean = false,
	                                 force: Boolean = false,
	                                 keep: Boolean = false,
	                                 copyScripts: Boolean = false,
	                                 jobs: Int = 4,
	                                 skip: Set[String] = Set.empty,
	                                 scripts: Option[Path] = None,
	                                 root: Option[Path] = None,
	                                 names: List[String] = Nil)

	private def parse(args: List[String], o: Options = Options()): Either[String, Options] = args match {
		case Nil                       => Right(o.copy(names = o.names.reverse))
		case "--fast" :: rest          => parse(rest, o.copy(fast = true))
		case "--e2e" :: rest           => parse(rest, o.copy(e2e = true))
		case "--list" :: rest          => parse(rest, o.copy(list = true))
		case "--force" :: rest         => parse(rest, o.copy(force = true))
		case "--keep" :: rest          => parse(rest, o.copy(keep = true))
		case "--copy-scripts" :: rest  => parse(rest, o.copy(copyScripts = true))
		case "--jobs" :: n :: rest if n.toIntOption.exists(_ > 0) => parse(rest, o.copy(jobs = n.toInt))
		case "--skip" :: names :: rest => parse(rest, o.copy(skip = o.skip ++ names.split(',').map(_.trim).filter(_.nonEmpty)))
		case "--scripts" :: dir :: rest => parse(rest, o.copy(scripts = Some(Path.of(dir).toAbsolutePath.normalize)))
		case "--root" :: dir :: rest   => parse(rest, o.copy(root = Some(Path.of(dir).toAbsolutePath.normalize)))
		case opt :: _ if opt.startsWith("-") => Left(s"Unknown or incomplete option: $opt")
		case name :: rest              => parse(rest, o.copy(names = name :: o.names))
	}

	private final case class Outcome(name: String, failures: List[String], output: String, seconds: Double)

	private def runCase(c: Case, cfg: Config): Outcome = {
		val ctx = new Ctx(cfg)
		val start = System.nanoTime()
		try c.body(ctx) catch {
			case t: Throwable => ctx.fail(s"the case threw $t${t.getStackTrace.headOption.fold("")(e => s" at $e")}")
		} finally ctx.close()
		Outcome(c.name, ctx.failures.toList, ctx.lastOutput, (System.nanoTime() - start) / 1e9)
	}

	// Locale.ROOT: the decimal separator must not depend on the machine
	private def seconds(o: Outcome): String = String.format(java.util.Locale.ROOT, "%.1fs", o.seconds)

	private def report(o: Outcome): Unit =
		if (o.failures.isEmpty) println(s"ok   ${o.name} (${seconds(o)})")
		else {
			println(s"FAIL ${o.name} (${seconds(o)})")
			o.failures.foreach(f => println(s"        $f"))
			o.output.linesIterator.take(12).foreach(l => println(s"        | $l"))
		}

	def main(args: Array[String]): Unit = sys.exit(run(args.toList))

	def run(args: List[String]): Int = parse(args) match {
		case Left(error) =>
			System.err.println(error)
			System.err.println(Usage)
			2
		case Right(o) =>
			val all = Cases.all
			if (o.list) {
				all.foreach(c => println(f"${c.kind.toString.toLowerCase}%-9s ${c.name}"))
				0
			} else sys.env.get("SCRIPTS_HOME").map(Path.of(_).toAbsolutePath.normalize) match {
				case None =>
					System.err.println("SCRIPTS_HOME is not set - start the self-test with tools/self-test")
					2
				case Some(home) => run(o, all, home)
			}
	}

	private def run(o: Options, all: List[Case], home: Path): Int = {
		val scriptsDir = o.scripts.getOrElse(home)
		val root = o.root.getOrElse(scriptsDir.getParent).toRealPath()
		val cfg = Config(scriptsDir, home.resolve("fixtures"), root, o.copyScripts, o.keep)

		val known = all.map(_.name).toSet
		val unknown = o.names.filterNot(known)
		val selected = all.filter { c =>
			!o.skip(c.name) && (
				if (o.names.nonEmpty) o.names.contains(c.name)
				else if (o.fast) c.kind != Kind.E2e
				else if (o.e2e) c.kind == Kind.E2e
				else true
			)
		}
		val (e2e, quick) = selected.partition(_.kind == Kind.E2e)

		// the real-sbt cases create and delete files under src/ - they must not get entangled with real work
		val srcStatus = if (e2e.isEmpty || o.force) None else Some(Proc.run(Seq("git", "status", "--porcelain", "--", "src"), root))
		if (srcStatus.exists(_.exit != 0)) {
			println(s"REFUSED: can't tell if src/ in $root has uncommitted changes - git status failed:")
			println(srcStatus.fold("")(_.out.trim))
			println("Run only the sandbox cases (--fast), or override with --force.")
			2
		} else if (srcStatus.exists(_.out.trim.nonEmpty)) {
			println("REFUSED: src/ has uncommitted changes - the real-sbt cases create and delete files there.")
			println("Either commit or stash them, run only the sandbox cases (--fast), or override with --force.")
			2
		} else {
			unknown.foreach(name => println(s"UNKNOWN CASE: $name"))

			// the sandbox cases are independent of each other - each has its own sandbox
			val pool = Executors.newFixedThreadPool(o.jobs)
			val quickOutcomes =
				try {
					given ExecutionContext = ExecutionContext.fromExecutor(pool)
					val running = quick.map(c => Future(runCase(c, cfg)))
					running.map { f => Await.result(f, Duration.Inf).tap(report) }
				} finally pool.shutdown()
			// the real-sbt cases share the repository - one at a time
			val e2eOutcomes = e2e.map(c => runCase(c, cfg).tap(report))

			val outcomes = quickOutcomes ++ e2eOutcomes
			val failed = outcomes.count(_.failures.nonEmpty) + unknown.size
			val total = outcomes.size + unknown.size
			println()
			if (failed == 0) {
				println(s"self-test: $total passed")
				0
			} else {
				println(s"self-test: $failed of $total FAILED")
				1
			}
		}
	}

	extension [A](a: A) private def tap(f: A => Unit): A = { f(a); a }
}

/** All the cases, in the order they run and are reported. */
object Cases {
	val all: List[Case] = InternalCases.cases ++ ContractCases.cases ++ E2eCases.cases
}
