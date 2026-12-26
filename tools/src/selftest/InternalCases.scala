package scripts.selftest

import scripts.*

import java.io.{ByteArrayInputStream, ByteArrayOutputStream, PrintStream}
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path}
import scala.jdk.CollectionConverters.*

/**
	* The cases which call the functions of the scripts directly, in this JVM - no process is started,
	* so they take milliseconds. They pin down the rules the scripts are built from: what counts as
	* a diagnostic, when a git command is dangerous, when a smoke "ran".
	*/
object InternalCases {
	private def internal(name: String)(body: Ctx => Unit): Case = Case(name, Kind.Internal, body)

	/** An sbt which runs nothing and answers every task with the same result. */
	private final class FakeSbt(result: SbtResult) extends Sbt {
		var tasks: List[String] = Nil
		override def run(task: String): SbtResult = { tasks = tasks :+ task; result }
	}

	/** A script environment in a temporary directory, with the streams captured. */
	private final class Io(val root: Path, val sbt: FakeSbt, stdin: String = "") {
		private val outBuf = new ByteArrayOutputStream()
		private val errBuf = new ByteArrayOutputStream()
		val env = new Env(root, sbt, new PrintStream(outBuf, true, UTF_8), new PrintStream(errBuf, true, UTF_8), new ByteArrayInputStream(stdin.getBytes(UTF_8)))
		def out: String = outBuf.toString(UTF_8)
		def err: String = errBuf.toString(UTF_8)
	}

	private val Ok = SbtResult("[success] Total time: 1 s\n", Some(0))

	private def io(ctx: Ctx, result: SbtResult = Ok, stdin: String = ""): Io =
		new Io(ctx.sandbox().root, new FakeSbt(result), stdin)

	private def captured(ctx: Ctx, fixture: String, exit: Int = 0): SbtResult =
		SbtResult(Sbt.normalize(ctx.fixture(fixture)), Some(exit))

	val cases: List[Case] = List(
		internal("diagnostics-headers") { ctx =>
			def parsed(line: String, expected: Option[Diagnostic]): Unit =
				ctx.same(Diagnostics.parse(line), expected, s"the diagnostic of <$line>")

			parsed("[error] -- [E008] Not Found Error: /r/src/A.scala:5:4 ", Some(Diagnostic(true, "/r/src/A.scala", 5, 4, Some("E008"), "Not Found")))
			parsed("[warn] -- [E198] Unused Symbol Warning: /r/src/B.scala:3:32 ", Some(Diagnostic(false, "/r/src/B.scala", 3, 32, Some("E198"), "Unused Symbol")))
			// no code in brackets: still a diagnostic
			parsed("[warn] -- Feature Warning: /r/src/C.scala:280:10 ", Some(Diagnostic(false, "/r/src/C.scala", 280, 10, None, "Feature")))
			// no title either
			parsed("[error] -- Error: /r/src/D.scala:1:2 ", Some(Diagnostic(true, "/r/src/D.scala", 1, 2, None, "")))
			// the compiler outside of sbt: no level tag, a rule of dashes after the position
			parsed("-- [E007] Type Mismatch Error: E.scala:12:7 -----------------------", Some(Diagnostic(true, "E.scala", 12, 7, Some("E007"), "Type Mismatch")))
			// a path with a space and a colon in it
			parsed("[error] -- [E006] Not Found Error: /my dir/C:/F.scala:7:15 ", Some(Diagnostic(true, "/my dir/C:/F.scala", 7, 15, Some("E006"), "Not Found")))

			// what must not pass for a diagnostic
			parsed("Warning: mocking up superclass for module class priv", None)
			parsed("[warn] one warning found", None)
			parsed("[error] three errors found", None)
			parsed("[error]   | Explanation (enabled by `-explain`)", None)
			parsed("[error]   | -- [E008] Not Found Error: quoted/In/An/Explanation.scala:1:1", None)
			parsed("[error] (Compile / compileIncremental) Compilation failed", None)
			parsed("[info] compiling 1 Scala source to /r/target/scala-3.9.0/classes ...", None)
		},
		internal("diagnostics-in-captured-outputs") { ctx =>
			def counts(fixture: String, errors: Int, warnings: Int): Unit = {
				val (es, ws) = Diagnostics.all(Sbt.normalize(ctx.fixture(fixture)).linesIterator.toList).partition(_.isError)
				ctx.same((es.size, ws.size), (errors, warnings), s"(errors, warnings) in $fixture")
			}
			counts("compile-ok", 0, 0)
			counts("compile-3-errors", 3, 0)
			counts("compile-coded-warnings", 0, 2)
			counts("compile-clean-ok", 0, 1)          // the feature warning, and not "Warning: mocking up..."
			counts("test-compile-error", 1, 0)        // the long explanation of the error adds nothing
			counts("run-smoke-compile-error", 1, 0)
			counts("probe-warning", 0, 1)
			counts("test-fail", 0, 0)
		},
		internal("diagnostics-table") { ctx =>
			def d(file: String) = Diagnostic(true, file, 1, 1, None, "")
			val table = Diagnostics.table(List(d("b"), d("c"), d("a"), d("c"), d("c"), d("a")))
			ctx.same(table, List("   3 c", "   2 a", "   1 b"), "the table: most first, by name among equals")
			ctx.same(Diagnostics.table((1 to 12345).map(_ => d("x")).toList), List("12345 x"), "a count wider than the column")
		},
		internal("sbt-normalize") { ctx =>
			val esc = "\u001b"
			ctx.same(Sbt.normalize(s"[$esc[31merror$esc[0m] boom"), "[error] boom", "colors")
			ctx.same(Sbt.normalize(s"$esc[2K$esc[1A[info] done"), "[info] done", "cursor movements")
			ctx.same(Sbt.normalize("  | => compile 1s\r[error] boom\n"), "  | => compile 1s\n[error] boom\n", "a carriage return")
			ctx.same(Sbt.normalize("a\r\nb\r\n"), "a\nb\n", "Windows line ends")
			ctx.same(Sbt.normalize("plain [info] text"), "plain [info] text", "a plain text")
		},
		internal("sbt-result") { ctx =>
			ctx.check(!SbtResult("[info] fine\n", Some(0)).failed, "exit 0 and no error line is a success")
			ctx.check(SbtResult("[info] fine\n", Some(1)).failed, "a non-zero exit code is a failure")
			ctx.check(SbtResult("[info] x\n[error] boom\n", Some(0)).failed, "an error line is a failure, whatever the exit code")
			ctx.check(SbtResult("", None).failed, "an sbt which did not finish is a failure")
			ctx.check(!SbtResult("text with [error] in the middle\n", Some(0)).failed, "an error tag inside a line is not an error line")
		},
		internal("sbt-cannot-start") { ctx =>
			val res = RealSbt(ctx.sandbox().root, 5, command = "no-such-sbt-command-at-all").run("compile")
			ctx.check(res.failed, "an sbt which can't be started is a failure")
			ctx.check(!res.timedOut, "...and not a timeout")
			ctx.check(res.output.contains("could not start no-such-sbt-command-at-all"), s"the reason is in the output: ${res.output}")
		},
		internal("sbt-timeout-kills-the-whole-tree") { ctx =>
			// like the real sbt: a launcher with the real work in a child process
			val root = ctx.sandbox().root
			val launcher = root.resolve("slow-sbt")
			Files.writeString(launcher, "#!/bin/sh\nsleep 120 &\necho $! > \"$0.pid\"\necho started\nwait\n", UTF_8)
			launcher.toFile.setExecutable(true)
			val start = System.nanoTime()
			val res = RealSbt(root, 2, command = launcher.toString).run("compile")
			val seconds = (System.nanoTime() - start) / 1e9
			ctx.check(res.timedOut, "the run timed out")
			ctx.same(res.exit, None, "the exit code of a run which timed out")
			ctx.same(res.limitSec, 2L, "the limit reported with the result")
			ctx.check(res.output.contains("started"), "what sbt printed before the limit is kept")
			ctx.check(seconds < 20, f"the run returned ${seconds}%.1f s after a limit of 2 s")
			val pidFile = root.resolve("slow-sbt.pid")
			if (!Files.exists(pidFile)) ctx.fail("the launcher did not start its child")
			else {
				val pid = Files.readString(pidFile, UTF_8).trim.toLong
				val deadline = System.nanoTime() + 5_000_000_000L
				def alive: Boolean = ProcessHandle.of(pid).map(_.isAlive).orElse(false)
				while (alive && System.nanoTime() < deadline) Thread.sleep(50)
				ctx.check(!alive, s"the child process $pid of the killed sbt is still running")
			}
		},
		internal("lines-with-context") { ctx =>
			val lines = Vector("a", "X1", "b", "c", "d", "X2", "X3", "e", "f", "g", "h", "X4")
			ctx.same(
				Lines.withContext(lines, after = 2)(_.startsWith("X")),
				Vector("X1", "b", "c", "--", "X2", "X3", "e", "f", "--", "X4"),
				"the picked lines with two lines of context"
			)
			ctx.same(Lines.withContext(lines, after = 2)(_ == "nope"), Vector.empty[String], "nothing picked")
			ctx.same(Lines.withContext(Vector("X", "a"), after = 0)(_ == "X"), Vector("X"), "no context")
		},
		internal("git-guard-dangerous") { ctx =>
			def dangerous(line: String, expected: Boolean): Unit = {
				val command :: args = line.split(' ').toList: @unchecked
				ctx.same(GitGuard.isDangerous(command, args), expected, s"is 'git $line' dangerous")
			}
			List(
				"stash pop", "stash apply", "stash clear", "stash drop", "stash pop stash@{1}",
				"reset --hard", "reset --hard HEAD~1", "reset -q --hard",
				"clean -f", "clean -fd", "clean -df", "clean -xdf", "clean -d -f", "clean --force", "clean -n -f",
				"checkout -- file.txt", "checkout HEAD -- file.txt", "checkout --", "restore -- file.txt", "restore --staged -- file.txt"
			).foreach(dangerous(_, true))
			List(
				"stash", "stash push", "stash list", "stash show -p", "stash push -m pop",
				"reset", "reset --soft HEAD~1", "reset HEAD file.txt", "reset --mixed",
				"clean -n", "clean -nd", "clean --dry-run", "clean -n -- -f",
				"checkout main", "checkout -b feature", "restore --staged file.txt",
				"status --short", "log --oneline", "commit -m --hard", "push --force", "diff -- file.txt"
			).foreach(dangerous(_, false))
		},
		internal("smoke-main-class") { ctx =>
			val src = Path.of("/r/src/main/scala")
			def mainClass(file: String): String = Smoke.mainClass(src, src.resolve(file))
			ctx.same(mainClass("io/github/makingthematrix/signals3/actors/MySmoke.scala"), "io.github.makingthematrix.signals3.actors.MySmoke", "a smoke in a package")
			ctx.same(mainClass("pkg/MySmoke.scala"), "pkg.MySmoke", "a smoke in a one-level package")
			ctx.same(mainClass("MySmoke.scala"), "MySmoke", "a smoke in the empty package")
		},
		internal("smoke-ran") { ctx =>
			def ran(fixture: String, expected: Boolean): Unit =
				ctx.same(Smoke.ran(captured(ctx, fixture)), expected, s"did the smoke of $fixture run")
			ran("run-smoke-ok", true)
			ran("run-smoke-failed", true)
			ran("run-smoke-crash", true)
			ran("run-smoke-compile-error", false)
			ran("run-no-main", false)
			ran("sbt-bad-command", false)
			// a compile error on a line of the harness quotes that line - which proves nothing
			val quoted = SbtResult(
				"""[info] compiling 1 Scala source to /r/target/scala-3.9.0/classes ...
				  |[error] -- [E006] Not Found Error: /r/src/main/scala/MySmoke.scala:7:6
				  |[error] 7 |		if (cond) println("PASS " + nme) else { failures ::= name; println("FAIL " + name) }
				  |[error]   |		                            ^^^
				  |[error]   |		                            Not found: nme
				  |[error] one error found
				  |[error] (Compile / compileIncremental) Compilation failed
				  |""".stripMargin, Some(1))
			ctx.same(Smoke.ran(quoted), false, "did a smoke run whose compile error quotes the harness")
			// a main which is not forked prints its lines without the level tag of sbt
			ctx.same(Smoke.ran(SbtResult("PASS first\nSMOKE OK\n", Some(0))), true, "did a smoke run which printed bare harness lines")
		},
		internal("mk-smoke-render") { ctx =>
			ctx.same(MkSmoke.Flavors.map(_.name), List("main", "actors", "priv", "stress"), "the flavors")
			MkSmoke.Flavors.foreach { flavor =>
				val text = MkSmoke.render("MySmoke", flavor)
				ctx.check(text.startsWith(s"package ${flavor.pkg}\n\n"), s"${flavor.name}: the package clause comes first")
				ctx.check(text.contains("\nobject MySmoke {\n"), s"${flavor.name}: the object has the given name")
				ctx.check(!text.contains("@"), s"${flavor.name}: a placeholder is left")
				// only the continuation lines of a doc comment start with spaces
				ctx.check(!text.linesIterator.exists(l => l.startsWith(" ") && !l.startsWith("  *")), s"${flavor.name}: a line is indented with spaces")
				ctx.check(!text.linesIterator.exists(l => l.nonEmpty && l.last.isWhitespace), s"${flavor.name}: a line ends with whitespace")
			}
		},
		internal("mk-smoke-names") { ctx =>
			val t = io(ctx)
			ctx.same(MkSmoke.run(List("../Escape"), t.env), 1, "the exit code for a name which is a path")
			ctx.same(MkSmoke.run(List("my-smoke"), t.env), 1, "the exit code for a name which is not an identifier")
			ctx.same(MkSmoke.run(List("A", "main", "extra"), t.env), 1, "the exit code for too many arguments")
			ctx.check(!Files.exists(t.root.resolve("src/main/scala/io/github/makingthematrix/Escape.scala")), "a file was created outside of the package")
			ctx.same(MkSmoke.run(List("--help"), t.env), 0, "the exit code of --help")
			ctx.check(t.out.contains("Usage: tools/mk-smoke"), "--help prints the usage")
		},
		internal("probe-directories") { ctx =>
			val t = io(ctx, stdin = "class P { }\n")
			val pkgDir = t.root.resolve("src/main/scala/io/github/makingthematrix/signals3")
			ctx.same(Probe.run(List("-p", "io.github.makingthematrix.signals3.brandnew.deeper"), t.env), 0, "the exit code of a probe into a new package")
			ctx.same(t.sbt.tasks, List("compile"), "the sbt tasks")
			ctx.check(!Files.exists(pkgDir.resolve("brandnew")), "the directories the probe created were left behind")
			ctx.check(Files.isDirectory(pkgDir.resolve("actors")), "an existing package directory was removed")
		},
		internal("probe-arguments") { ctx =>
			val t = io(ctx)
			ctx.same(Probe.run(List("-f", t.root.resolve("no-such-file.txt").toString), t.env), 1, "the exit code for a snippet file which does not exist")
			ctx.check(t.err.contains("No such file"), "the missing snippet file is named")
			ctx.same(Probe.run(List("-p", "not a package"), t.env), 1, "the exit code for a bad package name")
			ctx.same(Probe.run(List("-p"), t.env), 1, "the exit code for -p without a value")
			ctx.same(t.sbt.tasks, Nil, "the sbt tasks")
		},
		internal("probe-summary-of-three") { ctx =>
			// the compiler spells the numbers up to four out
			val three = SbtResult("[error] -- Error: /x/Other.scala:1:1\n[error] three errors found\n[error] (Compile / compileIncremental) Compilation failed\n", Some(1))
			val t = io(ctx, three, stdin = "class P { }\n")
			ctx.same(Probe.run(Nil, t.env), 1, "the exit code")
			ctx.check(t.out.contains("three errors found"), s"the summary is printed: ${t.out}")
			ctx.check(!t.out.contains("compiled cleanly"), "a failed probe is not clean")
		},
		internal("check-arguments") { ctx =>
			val t = io(ctx)
			ctx.same(Check.run(List("--dump"), t.env), 1, "the exit code for --dump without a file")
			ctx.same(Check.run(List("--help"), t.env), 0, "the exit code of --help")
			ctx.same(t.sbt.tasks, Nil, "the sbt tasks")
			ctx.same(Check.run(List("--clean", "--dump", t.root.resolve("d.txt").toString), t.env), 0, "the exit code of a clean check")
			ctx.same(t.sbt.tasks, List("clean; compile; Test / compile"), "the sbt tasks")
			ctx.same(Files.readString(t.root.resolve("d.txt"), UTF_8), Ok.output, "the dumped output")
		},
		internal("testsuite-report") { ctx =>
			val t = io(ctx, captured(ctx, "test-fail", exit = 1))
			ctx.same(TestSuite.run(List("--seq", "a.B", "c.D"), t.env), 1, "the exit code of a failing testsuite run")
			ctx.same(t.sbt.tasks, List("set Test / parallelExecution := false; testOnly a.B c.D"), "the sbt tasks")
			val report = t.out.linesIterator.toList
			ctx.same(report.count(_.startsWith("Test run ")), 2, "the suite result lines")
			ctx.same(report.count(_.startsWith("==> X ")), 2, "the failing tests")
			ctx.check(!t.out.contains("sbt failed before"), "a failed test is not an sbt failure")
		},
		internal("session-tag-show") { ctx =>
			val t = io(ctx)
			val doc = t.root.resolve("Task.md")
			Files.writeString(doc, "<!-- vibe-session: abc-123 -->\n# Task\n", UTF_8)
			ctx.same(SessionTag.run(List("show", "Task.md"), t.env), 0, "the exit code of show with a hashtag")
			ctx.same(t.out.trim, "abc-123", "show prints the stored hashtag")
		},
		internal("session-tag-show-missing") { ctx =>
			val t = io(ctx)
			val doc = t.root.resolve("Task.md")
			Files.writeString(doc, "# Task\nno hashtag here\n", UTF_8)
			ctx.same(SessionTag.run(List("show", "Task.md"), t.env), 2, "the exit code of show without a hashtag")
			ctx.check(t.err.contains("No vibe-session hashtag"), "the missing hashtag is reported")
		},
		internal("session-tag-check-match") { ctx =>
			val t = io(ctx)
			val doc = t.root.resolve("Task.md")
			Files.writeString(doc, "<!-- vibe-session: abc-123 -->\n# Task\n", UTF_8)
			ctx.same(SessionTag.run(List("check", "Task.md", "abc-123"), t.env), 0, "the exit code of check on match")
			ctx.check(t.out.contains("OK"), "check reports the match")
		},
		internal("session-tag-check-mismatch") { ctx =>
			val t = io(ctx)
			val doc = t.root.resolve("Task.md")
			Files.writeString(doc, "<!-- vibe-session: abc-123 -->\n# Task\n", UTF_8)
			ctx.same(SessionTag.run(List("check", "Task.md", "different-id"), t.env), 1, "the exit code of check on mismatch")
			ctx.check(t.out.contains("MISMATCH"), "check reports the mismatch")
			ctx.check(t.out.contains("ask the user"), "check reminds to ask the user")
		},
		internal("session-tag-check-no-tag") { ctx =>
			val t = io(ctx)
			val doc = t.root.resolve("Task.md")
			Files.writeString(doc, "# Task\n", UTF_8)
			ctx.same(SessionTag.run(List("check", "Task.md", "abc-123"), t.env), 2, "the exit code of check without a hashtag")
		},
		internal("session-tag-set-insert") { ctx =>
			val t = io(ctx)
			val doc = t.root.resolve("Task.md")
			Files.writeString(doc, "# Task\ncontent\n", UTF_8)
			ctx.same(SessionTag.run(List("set", "Task.md", "new-id"), t.env), 0, "the exit code of set")
			val lines = Files.readAllLines(doc, UTF_8).asScala.toVector
			ctx.same(lines.head, "<!-- vibe-session: new-id -->", "set inserts the hashtag as the first line")
			ctx.same(lines(1), "# Task", "the original first line is preserved")
		},
		internal("session-tag-set-replace") { ctx =>
			val t = io(ctx)
			val doc = t.root.resolve("Task.md")
			Files.writeString(doc, "<!-- vibe-session: old-id -->\n# Task\n", UTF_8)
			ctx.same(SessionTag.run(List("set", "Task.md", "new-id"), t.env), 0, "the exit code of set on replace")
			val lines = Files.readAllLines(doc, UTF_8).asScala.toVector
			ctx.same(lines.head, "<!-- vibe-session: new-id -->", "set replaces the existing hashtag")
			ctx.same(lines.length, 2, "no extra line is added")
		},
		internal("session-tag-usage") { ctx =>
			val t = io(ctx)
			ctx.same(SessionTag.run(List("--help"), t.env), 0, "the exit code of --help")
			ctx.check(t.out.contains("Usage: tools/session-tag"), "--help prints the usage")
			ctx.same(SessionTag.run(Nil, t.env), 2, "the exit code of no arguments")
			ctx.same(SessionTag.run(List("bad-command", "Task.md"), t.env), 2, "the exit code of an unknown command")
			ctx.same(SessionTag.run(List("show", "no-such-file.md"), t.env), 2, "the exit code of a missing file")
		},
		internal("test-scope-direct-spec") { ctx =>
			val t = io(ctx)
			// a main source with a matching spec -> the spec itself
			Files.writeString(t.root.resolve("src/main/scala/io/github/makingthematrix/signals3/Signal.scala"), "package x\n", UTF_8)
			val testDir = t.root.resolve("src/test/scala/io/github/makingthematrix/signals3")
			Files.createDirectories(testDir)
			Files.writeString(testDir.resolve("SignalSpec.scala"), "package x\n", UTF_8)

			ctx.same(TestScope.run(List("src/main/scala/io/github/makingthematrix/signals3/Signal.scala"), t.env), 0, "exit code")
			ctx.check(t.out.contains("io.github.makingthematrix.signals3.SignalSpec"), s"the direct spec is named: ${t.out}")
			ctx.check(!t.out.contains("signals3.*"), s"no package fallback when a direct spec exists: ${t.out}")
			ctx.check(t.out.contains("tools/testsuite 'io.github.makingthematrix.signals3.SignalSpec'"), s"the run command: ${t.out}")
		},
		internal("test-scope-package-fallback") { ctx =>
			val t = io(ctx)
			// a main source without a matching spec -> the package pattern
			Files.writeString(t.root.resolve("src/main/scala/io/github/makingthematrix/signals3/actors/BaseActor.scala"), "package x\n", UTF_8)
			// no BaseActorSpec.scala exists

			ctx.same(TestScope.run(List("src/main/scala/io/github/makingthematrix/signals3/actors/BaseActor.scala"), t.env), 0, "exit code")
			ctx.check(t.out.contains("io.github.makingthematrix.signals3.actors.*"), s"the package pattern: ${t.out}")
		},
		internal("test-scope-package-subsumes-spec") { ctx =>
			val t = io(ctx)
			// one file has a direct spec, another does not -> the package pattern subsumes both
			Files.writeString(t.root.resolve("src/main/scala/io/github/makingthematrix/signals3/actors/Persistence.scala"), "package x\n", UTF_8)
			Files.writeString(t.root.resolve("src/main/scala/io/github/makingthematrix/signals3/actors/BaseActor.scala"), "package x\n", UTF_8)
			val testDir = t.root.resolve("src/test/scala/io/github/makingthematrix/signals3/actors")
			Files.createDirectories(testDir)
			Files.writeString(testDir.resolve("PersistenceSpec.scala"), "package x\n", UTF_8)

			ctx.same(TestScope.run(List(
				"src/main/scala/io/github/makingthematrix/signals3/actors/Persistence.scala",
				"src/main/scala/io/github/makingthematrix/signals3/actors/BaseActor.scala"
			), t.env), 0, "exit code")
			ctx.check(t.out.contains("io.github.makingthematrix.signals3.actors.*"), s"the package pattern subsumes: ${t.out}")
			ctx.check(!t.out.contains("PersistenceSpec"), s"the subsumed spec is not listed separately: ${t.out}")
		},
		internal("test-scope-test-file") { ctx =>
			val t = io(ctx)
			// a changed spec file runs itself
			val testDir = t.root.resolve("src/test/scala/io/github/makingthematrix/signals3/actors")
			Files.createDirectories(testDir)
			Files.writeString(testDir.resolve("ActorSpec.scala"), "package x\n", UTF_8)

			ctx.same(TestScope.run(List("src/test/scala/io/github/makingthematrix/signals3/actors/ActorSpec.scala"), t.env), 0, "exit code")
			ctx.check(t.out.contains("io.github.makingthematrix.signals3.actors.ActorSpec"), s"the spec itself: ${t.out}")
			ctx.check(!t.out.contains("actors.*"), s"no package pattern for a spec file: ${t.out}")
		},
		internal("test-scope-test-helper") { ctx =>
			val t = io(ctx)
			// a non-spec test file (a helper) -> its package's specs
			val testDir = t.root.resolve("src/test/scala/io/github/makingthematrix/signals3/actors")
			Files.createDirectories(testDir)
			Files.writeString(testDir.resolve("Utils.scala"), "package x\n", UTF_8)

			ctx.same(TestScope.run(List("src/test/scala/io/github/makingthematrix/signals3/actors/Utils.scala"), t.env), 0, "exit code")
			ctx.check(t.out.contains("io.github.makingthematrix.signals3.actors.*"), s"the package pattern for a helper: ${t.out}")
		},
		internal("test-scope-unscoped") { ctx =>
			val t = io(ctx)
			// a file outside the source trees -> the full suite
			ctx.same(TestScope.run(List("build.sbt"), t.env), 0, "exit code")
			ctx.check(t.out.contains("Cannot be scoped"), s"the unscoped warning: ${t.out}")
			ctx.check(t.out.contains("tools/testsuite --all"), s"the full suite command: ${t.out}")
		},
		internal("test-scope-mixed-unscoped") { ctx =>
			val t = io(ctx)
			// a scoped file and an unscoped one -> the full suite wins
			Files.writeString(t.root.resolve("src/main/scala/io/github/makingthematrix/signals3/Signal.scala"), "package x\n", UTF_8)
			val testDir = t.root.resolve("src/test/scala/io/github/makingthematrix/signals3")
			Files.createDirectories(testDir)
			Files.writeString(testDir.resolve("SignalSpec.scala"), "package x\n", UTF_8)

			ctx.same(TestScope.run(List(
				"src/main/scala/io/github/makingthematrix/signals3/Signal.scala",
				"build.sbt"
			), t.env), 0, "exit code")
			ctx.check(t.out.contains("tools/testsuite --all"), s"the full suite wins: ${t.out}")
		},
		internal("test-scope-seq-flag") { ctx =>
			val t = io(ctx)
			Files.writeString(t.root.resolve("src/main/scala/io/github/makingthematrix/signals3/Signal.scala"), "package x\n", UTF_8)
			val testDir = t.root.resolve("src/test/scala/io/github/makingthematrix/signals3")
			Files.createDirectories(testDir)
			Files.writeString(testDir.resolve("SignalSpec.scala"), "package x\n", UTF_8)

			ctx.same(TestScope.run(List("--seq", "src/main/scala/io/github/makingthematrix/signals3/Signal.scala"), t.env), 0, "exit code")
			ctx.check(t.out.contains("--seq"), s"--seq is passed through: ${t.out}")
		},
		internal("test-scope-all-flag") { ctx =>
			val t = io(ctx)
			Files.writeString(t.root.resolve("src/main/scala/io/github/makingthematrix/signals3/Signal.scala"), "package x\n", UTF_8)
			val testDir = t.root.resolve("src/test/scala/io/github/makingthematrix/signals3")
			Files.createDirectories(testDir)
			Files.writeString(testDir.resolve("SignalSpec.scala"), "package x\n", UTF_8)

			ctx.same(TestScope.run(List("--all", "src/main/scala/io/github/makingthematrix/signals3/Signal.scala"), t.env), 0, "exit code")
			ctx.check(t.out.contains("or the full suite"), s"--all prints the alternative: ${t.out}")
			ctx.check(t.out.contains("tools/testsuite --all"), s"the full suite command is printed: ${t.out}")
		},
		internal("test-scope-no-files") { ctx =>
			val t = io(ctx)
			// no git repo in the sandbox, so git diff fails -> no changed files
			ctx.same(TestScope.run(Nil, t.env), 0, "exit code")
			ctx.check(t.out.contains("No changed files") || t.err.contains("git diff failed"), s"handles empty git diff: out=${t.out} err=${t.err}")
		},
		internal("test-scope-help") { ctx =>
			val t = io(ctx)
			ctx.same(TestScope.run(List("--help"), t.env), 0, "the exit code of --help")
			ctx.check(t.out.contains("Usage: tools/test-scope"), "--help prints the usage")
		},
		internal("test-scope-bad-option") { ctx =>
			val t = io(ctx)
			ctx.same(TestScope.run(List("--bogus"), t.env), 1, "the exit code of a bad option")
			ctx.check(t.err.contains("Unknown option"), "the error is reported")
		}
	)
}
