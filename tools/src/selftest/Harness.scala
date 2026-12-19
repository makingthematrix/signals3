package scripts.selftest

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path, StandardCopyOption}
import java.util.Comparator
import scala.collection.mutable.ListBuffer
import scala.jdk.CollectionConverters.*
import scala.util.chaining.scalaUtilChainingOps

/**
	* The settings of one self-test run.
	*
	* @param scriptsDir  the directory with the scripts under test
	* @param fixturesDir the directory with the captured sbt outputs
	* @param repoRoot    the repository the real-sbt cases work in
	* @param copyScripts copy the scripts into every sandbox instead of pointing them at it with
	*                    `SCRIPTS_REPO_ROOT` - for scripts which find the repository by their own location
	* @param keep        keep the sandboxes after the run, for debugging
	*/
final case class Config(scriptsDir: Path, fixturesDir: Path, repoRoot: Path, copyScripts: Boolean, keep: Boolean)

enum Kind {
	/** A black-box case: a script runs in a sandbox, with a fake sbt replaying a captured output. */
	case Contract
	/** A check of the functions of the scripts, called directly in this JVM. */
	case Internal
	/** A black-box case which runs the real sbt in the repository - slow. */
	case E2e
}

final case class Case(name: String, kind: Kind, body: Ctx => Unit)

/** The state of one running case: its failures, the last output (shown when the case fails), its sandboxes. */
final class Ctx(val cfg: Config) {
	val failures: ListBuffer[String] = ListBuffer.empty
	var lastOutput: String = ""
	private val sandboxes = ListBuffer.empty[Sandbox]

	def fail(msg: String): Unit = failures += msg
	def check(cond: Boolean, msg: => String): Unit = if (!cond) fail(msg)
	def same[A](obtained: A, expected: A, what: String): Unit =
		if (obtained != expected) fail(s"$what: want <$expected>, got <$obtained>")

	def sandbox(): Sandbox = Sandbox.create(this).tap(sandboxes += _)
	def close(): Unit = if (!cfg.keep) sandboxes.foreach(_.delete())

	def fixture(name: String): String = Files.readString(cfg.fixturesDir.resolve(s"sbt-$name.txt"), UTF_8)

	/** Runs a script in the repository of the run (not in a sandbox) - for the real-sbt cases. */
	def runInRepo(script: String, args: String*)(stdin: String = ""): Run = {
		val cmd = cfg.scriptsDir.resolve(script).toString +: args
		val env = Map("SCRIPTS_REPO_ROOT" -> cfg.repoRoot.toString)
		new Run(Proc.run(cmd, cfg.repoRoot, env, stdin), this)
	}
}

/** The result of running a script, with the checks reported to the case. */
final class Run(val result: Proc.Result, ctx: Ctx) {
	ctx.lastOutput = result.out

	def out: String = result.out
	def lines: List[String] = result.lines

	def exit(code: Int): Run = {
		ctx.check(result.exit == code, s"exit code: want $code, got ${result.exit}")
		this
	}

	def exitNot(code: Int): Run = {
		ctx.check(result.exit != code, s"exit code: want anything but $code")
		this
	}

	/** A plain substring check - deliberately not a regex. */
	def has(text: String): Run = {
		ctx.check(result.out.contains(text), s"missing in output: $text")
		this
	}

	def lacks(text: String): Run = {
		ctx.check(!result.out.contains(text), s"unexpected in output: $text")
		this
	}

	/** Some line of the output contains a match of the regex. */
	def hasLine(regex: String): Run = {
		val r = regex.r
		ctx.check(result.lines.exists(l => r.findFirstIn(l).isDefined), s"no output line matches: $regex")
		this
	}

	/** Some line of the output, without the surrounding whitespace, is exactly the given text. */
	def hasTrimmedLine(text: String): Run = {
		ctx.check(result.lines.exists(_.trim == text), s"no output line is: $text")
		this
	}

	/** The output reports exactly `n` of something, e.g. "3 errors" - and not "13 errors". */
	def hasCount(n: Int, what: String): Run = hasLine(s"(?<![0-9])$n $what")

	def within(seconds: Long): Run = {
		ctx.check(result.millis <= seconds * 1000, s"took ${result.millis} ms, want at most $seconds s")
		this
	}
}

/** One call of the fake sbt, as it recorded it. */
final case class SbtCall(cwd: String, args: List[String]) {
	/** The sbt task - the last argument, after the flags. */
	def task: String = args.lastOption.getOrElse("")
	def flags: List[String] = args.dropRight(1)
}

/**
	* A throwaway copy of the parts of the repository the scripts touch: the main source tree with the
	* packages of the library, optionally a copy of the scripts, and - instead of the real sbt - a fake
	* one, first on the `PATH`, which records its calls and replays a captured output.
	*/
final class Sandbox private (ctx: Ctx, base: Path) {
	import Sandbox.*

	val root: Path = base.resolve("repo")
	val srcMain: Path = root.resolve("src/main/scala")
	val mainPkg: Path = srcMain.resolve("io/github/makingthematrix/signals3")

	private val fake = base.resolve("fake")
	private val sbtLog = fake.resolve("sbt.log")
	private val sbtOut = fake.resolve("sbt.out")
	private val snapshots = fake.resolve("snapshots")
	private var sbtEnv = Map("FAKE_SBT_EXIT" -> "99")

	private def init(): Unit = {
		Files.createDirectories(mainPkg.resolve("actors"))
		Files.createDirectories(mainPkg.resolve("priv"))
		Files.createDirectories(fake.resolve("bin"))
		Files.createDirectories(snapshots)
		val sbt = fake.resolve("bin/sbt")
		Files.writeString(sbt, FakeSbt, UTF_8)
		sbt.toFile.setExecutable(true)
		Files.writeString(sbtOut, "fake sbt: no output was configured for this case\n", UTF_8)
		if (ctx.cfg.copyScripts) copyTools()
	}

	/** Copies the launchers and the build-loop project, without Scala CLI's generated state. */
	private def copyTools(): Unit = {
		val targetHome = Files.createDirectories(root.resolve("tools"))
		Files.list(ctx.cfg.scriptsDir).iterator().asScala.filter(Files.isRegularFile(_)).foreach { f =>
			Files.copy(f, targetHome.resolve(f.getFileName), StandardCopyOption.COPY_ATTRIBUTES)
		}
		val sourceProject = ctx.cfg.scriptsDir.resolve("src")
		if (Files.isDirectory(sourceProject)) {
			Files.walk(sourceProject).iterator().asScala.filter(Files.isRegularFile(_)).foreach { f =>
				val rel = sourceProject.relativize(f)
				val generated = rel.iterator().asScala.exists(_.toString.startsWith("."))
				if (!generated) {
					val to = targetHome.resolve("src").resolve(rel)
					Files.createDirectories(to.getParent)
					Files.copy(f, to, StandardCopyOption.COPY_ATTRIBUTES)
				}
			}
		}
	}

	def delete(): Unit =
		if (Files.exists(base))
			Files.walk(base).sorted(Comparator.reverseOrder[Path]()).iterator().asScala.foreach(Files.deleteIfExists(_))

	// ------------------------------------------------------------------ the fake sbt

	/** The next sbt call prints the given text and exits with the given code. */
	def sbtPrints(text: String, exit: Int = 0, sleepSec: Int = 0): Unit = {
		Files.writeString(sbtOut, text.replace("@ROOT@", root.toString), UTF_8)
		sbtEnv = Map("FAKE_SBT_EXIT" -> exit.toString, "FAKE_SBT_SLEEP" -> sleepSec.toString)
	}

	/** The next sbt call replays a captured output - see `tools/fixtures`. */
	def sbtReplays(fixture: String, exit: Int = 0): Unit = sbtPrints(ctx.fixture(fixture), exit)

	def sbtCalls: List[SbtCall] =
		if (!Files.exists(sbtLog)) Nil
		else {
			val calls = ListBuffer.empty[SbtCall]
			var cwd = ""
			var args = List.empty[String]
			Files.readAllLines(sbtLog, UTF_8).asScala.foreach {
				case s"cwd=$dir" => cwd = dir
				case s"arg=$arg" => args = args :+ arg
				case "end"       => calls += SbtCall(cwd, args); args = Nil
				case _           =>
			}
			calls.toList
		}

	/** The probe files as they were at the moment sbt ran: the path in the tree and the content. */
	def probesSeenBySbt: List[(path: String, content: String)] = {
		val paths = snapshots.resolve("paths")
		if (!Files.exists(paths)) Nil
		else Files.readAllLines(paths, UTF_8).asScala.toList.map { p =>
			(p, Files.readString(snapshots.resolve(Path.of(p).getFileName), UTF_8))
		}
	}

	// ------------------------------------------------------------------ running the scripts

	def script(name: String): Path =
		if (ctx.cfg.copyScripts) root.resolve("tools").resolve(name) else ctx.cfg.scriptsDir.resolve(name)

	private def env(extra: Map[String, String]): Map[String, String] =
		Map(
			"PATH"                -> s"${fake.resolve("bin")}:${sys.env.getOrElse("PATH", "")}",
			"SCRIPTS_REPO_ROOT"   -> root.toString,
			"FAKE_SBT_LOG"        -> sbtLog.toString,
			"FAKE_SBT_OUT"        -> sbtOut.toString,
			"FAKE_SBT_ROOT"       -> root.toString,
			"FAKE_SBT_SNAPSHOTS"  -> snapshots.toString,
			// the git of the sandbox must not depend on the configuration of the machine
			"GIT_CONFIG_GLOBAL"   -> "/dev/null",
			"GIT_CONFIG_NOSYSTEM" -> "1",
			"GIT_AUTHOR_NAME"     -> "self-test",
			"GIT_AUTHOR_EMAIL"    -> "self-test@example.com",
			"GIT_COMMITTER_NAME"  -> "self-test",
			"GIT_COMMITTER_EMAIL" -> "self-test@example.com"
		) ++ sbtEnv ++ extra

	def run(name: String, args: String*): Run = runWith(name, args.toList)

	def runWith(name: String,
	            args: List[String],
	            stdin: String = "",
	            cwd: Path = root,
	            extraEnv: Map[String, String] = Map.empty): Run = {
		val unset: Set[String] =
			if (ctx.cfg.copyScripts) Set("SCRIPTS_HOME", "SCRIPTS_REPO_ROOT") else Set.empty
		new Run(Proc.run(script(name).toString +: args, cwd, env(extraEnv), stdin, timeoutSec = 120, unsetEnv = unset), ctx)
	}

	// ------------------------------------------------------------------ the files of the sandbox

	def write(rel: String, content: String): Path = {
		val f = root.resolve(rel)
		Files.createDirectories(f.getParent)
		Files.writeString(f, content, UTF_8)
	}

	def read(rel: String): String = Files.readString(root.resolve(rel), UTF_8)
	def exists(rel: String): Boolean = Files.exists(root.resolve(rel))

	def present(rel: String): Unit = ctx.check(exists(rel), s"file missing: $rel")
	def absent(rel: String): Unit = ctx.check(!exists(rel), s"file still present: $rel")

	/** The temporary files of `tools/probe` in the source tree - there should be none after a run. */
	def probesLeft: List[String] =
		Files.walk(srcMain).iterator().asScala
			.filter(p => Files.isRegularFile(p) && p.getFileName.toString.startsWith("ProbeTmp"))
			.map(p => root.relativize(p).toString).toList

	def noProbeLeft(): Unit = ctx.check(probesLeft.isEmpty, s"probe input file left behind: ${probesLeft.mkString(", ")}")

	// ------------------------------------------------------------------ a git repository for git-guard

	/** A separate directory - not the sandbox root, so the scripts copied there do not make it dirty. */
	val gitRepo: Path = base.resolve("gitrepo")

	def git(args: String*): Proc.Result = Proc.run("git" +: args, gitRepo, env(Map.empty))

	/**
		* Creates a repository with one commit and, on top of it: a stash (if asked for), a modified
		* tracked file, and an untracked file - the things the dangerous git commands destroy.
		*/
	def initGitRepo(withStash: Boolean = true): Unit = {
		Files.createDirectories(gitRepo)
		def must(args: String*): Unit = {
			val r = git(args*)
			ctx.check(r.exit == 0, s"sandbox setup: git ${args.mkString(" ")} failed: ${r.out}")
		}
		must("init", "-q")
		Files.writeString(gitRepo.resolve("tracked.txt"), "committed\n", UTF_8)
		must("add", "tracked.txt")
		must("commit", "-q", "-m", "init")
		if (withStash) {
			Files.writeString(gitRepo.resolve("tracked.txt"), "stashed\n", UTF_8)
			must("stash", "push", "-q", "-m", "a stash of somebody else")
		}
		Files.writeString(gitRepo.resolve("tracked.txt"), "modified\n", UTF_8)
		Files.writeString(gitRepo.resolve("untracked.txt"), "untracked\n", UTF_8)
	}

	def gitFile(name: String): Option[String] = {
		val f = gitRepo.resolve(name)
		if (Files.exists(f)) Some(Files.readString(f, UTF_8)) else None
	}

	def stashCount: Int = git("stash", "list").lines.count(_.nonEmpty)

	def guard(args: String*): Run = runWith("git-guard", args.toList, cwd = gitRepo)
}

object Sandbox {
	def create(ctx: Ctx): Sandbox = {
		// the real path: on macOS the temporary directory sits behind a symlink, and the scripts
		// report the paths as they resolve them
		val base = Files.createTempDirectory("scripts-self-test-").toRealPath()
		new Sandbox(ctx, base).tap(_.init())
	}

	/**
		* The stand-in for sbt. It is a shell script because the scripts under test start it as `sbt` from
		* the `PATH`; it makes no decisions, so there is nothing in it for a shell pitfall to break:
		* it records how it was called, copies the probe files which exist at that moment (the probe
		* deletes them when it is done), replays the configured output - with `@PROBE@` replaced by the
		* name of the probe file - and exits with the configured code.
		*/
	private val FakeSbt: String =
		"""#!/bin/sh
		  |{
		  |	printf 'cwd=%s\n' "$PWD"
		  |	for a in "$@"; do printf 'arg=%s\n' "$a"; done
		  |	printf 'end\n'
		  |} >> "$FAKE_SBT_LOG"
		  |
		  |PROBE=""
		  |for f in $(find "$FAKE_SBT_ROOT/src" -type f -name 'ProbeTmp*.scala'); do
		  |	printf '%s\n' "${f#"$FAKE_SBT_ROOT"/}" >> "$FAKE_SBT_SNAPSHOTS/paths"
		  |	cp "$f" "$FAKE_SBT_SNAPSHOTS/"
		  |	PROBE="$(basename "$f" .scala)"
		  |done
		  |
		  |if [ "${FAKE_SBT_SLEEP:-0}" != "0" ]; then sleep "$FAKE_SBT_SLEEP"; fi
		  |sed "s|@PROBE@|$PROBE|g" "$FAKE_SBT_OUT"
		  |exit "${FAKE_SBT_EXIT:-0}"
		  |""".stripMargin
}
