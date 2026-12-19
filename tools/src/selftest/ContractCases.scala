package scripts.selftest

import java.nio.file.Files

/**
	* The black-box cases: every script is run as a command in a sandbox, with a fake sbt which replays
	* an output captured from the real one. They check what a user of the scripts relies on - the exit
	* code, the markers in the output, the sbt task which was run, and the files left behind - and
	* nothing about how a script is written, so the same cases hold for any implementation.
	*/
object ContractCases {
	private val SbtFlags = List("-Dsbt.log.noformat=true", "-Dsbt.supershell=false", "-batch")
	private val MainPkg = "io.github.makingthematrix.signals3"
	private val MainDir = "src/main/scala/io/github/makingthematrix/signals3"

	private def contract(name: String)(body: Ctx => Unit): Case = Case(name, Kind.Contract, body)

	/** sbt was called exactly once, from the root of the repository, with the standard flags and the given task. */
	private def sbtRan(sb: Sandbox, task: String)(using ctx: Ctx): Unit =
		sb.sbtCalls match {
			case List(call) =>
				ctx.same(call.task, task, "sbt task")
				ctx.same(call.flags, SbtFlags, "sbt flags")
				ctx.same(call.cwd, sb.root.toString, "sbt working directory")
			case calls => ctx.fail(s"sbt calls: want 1, got ${calls.size}")
		}

	private def sbtNotRun(sb: Sandbox)(using ctx: Ctx): Unit =
		ctx.check(sb.sbtCalls.isEmpty, s"sbt was run: ${sb.sbtCalls.map(_.task).mkString(", ")}")

	// ====================================================================== check

	private val check = List(
		contract("check-ok") { ctx =>
			given Ctx = ctx
			val sb = ctx.sandbox()
			sb.sbtReplays("compile-ok")
			sb.run("check").exit(0).has("compile (main + test): OK").hasCount(0, "errors").hasCount(0, "warnings")
			sbtRan(sb, "compile; Test / compile")
		},
		contract("check-location-root") { ctx =>
			given Ctx = ctx
			val sb = ctx.sandbox()
			sb.sbtReplays("compile-ok")
			// outside the repository: only the launcher location or SCRIPTS_REPO_ROOT can find it
			sb.runWith("check", Nil, cwd = sb.root.getParent).exit(0).has("compile (main + test): OK")
			sbtRan(sb, "compile; Test / compile")
		},
		contract("check-clean") { ctx =>
			given Ctx = ctx
			val sb = ctx.sandbox()
			sb.sbtReplays("compile-ok")
			sb.run("check", "--clean").exit(0).has("compile (main + test): OK")
			sbtRan(sb, "clean; compile; Test / compile")
		},
		contract("check-errors") { ctx =>
			val sb = ctx.sandbox()
			sb.sbtReplays("compile-3-errors", exit = 1)
			sb.run("check").exit(1)
				.has("compile (main + test): FAILED").hasCount(3, "errors").hasCount(0, "warnings")
				.has("first compiler error:").has("StdSelfTestBroken.scala:5:4").has("a.onBeatNoSuchMethod1(42)")
				.has("value onBeatNoSuchMethod1 is not a member").lacks("onBeatNoSuchMethod2")
				.has("errors per file:")
				.hasTrimmedLine(s"3 ${sb.root}/$MainDir/actors/StdSelfTestBroken.scala")
		},
		contract("check-first-error-after-warnings") { ctx =>
			val sb = ctx.sandbox()
			sb.sbtPrints(ctx.fixture("compile-coded-warnings") + ctx.fixture("test-compile-error"), exit = 1)
			sb.run("check").exit(1).hasCount(1, "errors").hasCount(2, "warnings")
				.has("first compiler error:").has("StdSelfTestBrokenSpec.scala:7:15").has("Not found: noSuchValueAnywhere")
				.lacks("Unused Symbol Warning").lacks("Explanation (enabled by").has("warnings per file:")
		},
		contract("check-many-errors") { ctx =>
			// the output of a badly broken build is bigger than a pipe buffer
			val sb = ctx.sandbox()
			val perFile = List(("actors/BrokenA.scala", 70), ("BrokenB.scala", 40), ("priv/BrokenC.scala", 10))
			sb.sbtPrints(Fixtures.manyErrors(ctx.fixture("compile-3-errors"), perFile), exit = 1)
			val run = sb.run("check").exit(1).has("compile (main + test): FAILED").hasCount(120, "errors")
			val table = run.lines.dropWhile(_ != "errors per file:").drop(1).map(_.trim)
			ctx.same(
				table,
				List(s"70 ${sb.root}/$MainDir/actors/BrokenA.scala", s"40 ${sb.root}/$MainDir/BrokenB.scala", s"10 ${sb.root}/$MainDir/priv/BrokenC.scala"),
				"the per-file table, most errors first"
			)
		},
		contract("check-coded-warnings") { ctx =>
			val sb = ctx.sandbox()
			sb.sbtReplays("compile-coded-warnings")
			sb.run("check").exit(0)
				.has("compile (main + test): OK").hasCount(0, "errors").hasCount(2, "warnings")
				.has("warnings per file:").lacks("first compiler error:")
				.hasTrimmedLine(s"2 ${sb.root}/$MainDir/StdSelfTestWarn.scala")
		},
		contract("check-uncoded-warning") { ctx =>
			// a feature warning has no [Exxx] code in its header - it is a warning all the same
			val sb = ctx.sandbox()
			sb.sbtReplays("compile-clean-ok")
			sb.run("check", "--clean").exit(0)
				.has("compile (main + test): OK").hasCount(0, "errors").hasCount(1, "warnings")
				.has("warnings per file:")
				.hasTrimmedLine(s"1 ${sb.root}/src/test/scala/io/github/makingthematrix/signals3/actors/ActorSpec.scala")
		},
		contract("check-sbt-error") { ctx =>
			// sbt fails before it compiles anything: no compiler diagnostics, still a failure
			val sb = ctx.sandbox()
			sb.sbtReplays("sbt-bad-command", exit = 1)
			sb.run("check").exit(1).has("compile (main + test): FAILED").hasCount(0, "errors").has("sbt failed:").lacks("first compiler error:")
		},
		contract("check-colors-and-progress") { ctx =>
			// ANSI colors and carriage returns in the sbt output must not hide the diagnostics
			val sb = ctx.sandbox()
			sb.sbtPrints(Fixtures.paintedWithProgress(ctx.fixture("compile-3-errors")), exit = 1)
			sb.run("check").exit(1).has("compile (main + test): FAILED").hasCount(3, "errors")
				.hasTrimmedLine(s"3 ${sb.root}/$MainDir/actors/StdSelfTestBroken.scala")
		},
		contract("check-dump") { ctx =>
			val sb = ctx.sandbox()
			sb.sbtReplays("compile-3-errors", exit = 1)
			val dump = sb.root.resolve("check.dump")
			sb.run("check", "--dump", dump.toString).exit(1).hasCount(3, "errors")
			ctx.check(Files.exists(dump), "--dump file missing")
			if (Files.exists(dump)) {
				val text = Files.readString(dump)
				ctx.check(text.contains("StdSelfTestBroken.scala:5:4"), "--dump file lacks the diagnostics")
				ctx.check(text.contains("welcome to sbt"), "--dump file lacks the rest of the sbt output")
			}
		},
		contract("check-unknown-option") { ctx =>
			given Ctx = ctx
			val sb = ctx.sandbox()
			sb.run("check", "--frobnicate").exit(1).has("Unknown option: --frobnicate")
			sbtNotRun(sb)
		}
	)

	// ====================================================================== testsuite

	private val SuiteA = s"$MainPkg.InitializableSpec"
	private val SuiteB = s"$MainPkg.actors.ActorBehaviorsSpec"

	private val testsuite = List(
		contract("testsuite-usage") { ctx =>
			given Ctx = ctx
			val sb = ctx.sandbox()
			sb.run("testsuite").exit(1).has("Usage: tools/testsuite")
			sbtNotRun(sb)
		},
		contract("testsuite-pass") { ctx =>
			given Ctx = ctx
			val sb = ctx.sandbox()
			sb.sbtReplays("test-pass")
			sb.run("testsuite", SuiteA, SuiteB).exit(0)
				.has(s"Test run $SuiteA finished: 0 failed, 0 ignored, 4 total")
				.has(s"Test run $SuiteB finished: 0 failed, 0 ignored, 22 total")
				.has("Passed: Total 26, Failed 0, Errors 0, Passed 26")
				.lacks("\u001b")       // munit paints its output even when sbt does not
				.lacks("failing tests:")
			sbtRan(sb, s"testOnly $SuiteA $SuiteB")
		},
		contract("testsuite-all") { ctx =>
			given Ctx = ctx
			val sb = ctx.sandbox()
			sb.sbtReplays("test-pass")
			sb.run("testsuite", "--all").exit(0).has("Passed: Total 26")
			sbtRan(sb, "test")
		},
		contract("testsuite-all-seq-dump") { ctx =>
			given Ctx = ctx
			val sb = ctx.sandbox()
			val dump = sb.root.resolve("full suite.log")
			sb.sbtReplays("test-pass-seq")
			sb.run("testsuite", "--dump", dump.toString, "--all", "--seq").exit(0).has("Passed: Total 26").lacks("welcome to sbt")
			sbtRan(sb, "set Test / parallelExecution := false; test")
			ctx.check(Files.readString(dump).contains("welcome to sbt"), "the full log includes sbt startup")
		},
		contract("testsuite-dump-failure") { ctx =>
			val sb = ctx.sandbox()
			val dump = sb.root.resolve("failed.log")
			val log = ctx.fixture("test-fail").replace("@ROOT@", sb.root.toString)
			sb.sbtPrints(log.stripSuffix("\n") + "\r[info] final log line\n", exit = 1)
			sb.run("testsuite", SuiteA, "--dump", dump.toString).exit(1).has("Failed: Total 7").lacks("final log line")
			val text = Files.readString(dump)
			ctx.check(text.contains("welcome to sbt") && text.endsWith("\n[info] final log line\n"), "the dump includes the full run")
			ctx.check(!text.contains('\r') && !text.contains('\u001b'), "the dump is normalized")
		},
		contract("testsuite-invalid-selection") { ctx =>
			given Ctx = ctx
			val sb = ctx.sandbox()
			sb.run("testsuite", SuiteA, "--all").exit(1).has("not both")
			sb.run("testsuite", "--all", "--dump").exit(1).has("Missing the file name")
			sb.run("testsuite", "--dump", "--all").exit(1).has("Missing the file name")
			sbtNotRun(sb)
		},
		contract("testsuite-seq") { ctx =>
			given Ctx = ctx
			val sb = ctx.sandbox()
			sb.sbtReplays("test-pass-seq")
			sb.run("testsuite", "--seq", SuiteA, SuiteB).exit(0).has("Passed: Total 26")
			sbtRan(sb, s"set Test / parallelExecution := false; testOnly $SuiteA $SuiteB")
		},
		contract("testsuite-fail") { ctx =>
			val sb = ctx.sandbox()
			sb.sbtReplays("test-fail", exit = 1)
			sb.run("testsuite", s"$MainPkg.StdSelfTestFailingSpec", SuiteA).exit(1)
				.has(s"Test run $MainPkg.StdSelfTestFailingSpec finished: 2 failed, 0 ignored, 3 total")
				.has(s"Test run $SuiteA finished: 0 failed")
				.has("failing tests:")
				.has(s"==> X $MainPkg.StdSelfTestFailingSpec.fails on a comparison")
				.has("StdSelfTestFailingSpec.scala:12")           // the location of the assertion
				.has("12:\t\tassertEquals(obtained, 3)")            // and its line, from the context
				.has("values are not the same")                    // the failure message
				.has("=> Diff (- expected, + obtained)")            // and the expected/obtained values
				.has("-3")
				.has("+2")
				.has(s"==> X $MainPkg.StdSelfTestFailingSpec.fails with an exception")
				.has("java.lang.IllegalStateException: boom")
				.lacks("at munit.FunSuite.assertEquals")           // the stack-trace frames are dropped
				.has("Failed: Total 7, Failed 2, Errors 0, Passed 5")
				.has("Failed tests")
				.lacks("\u001b")
		},
		contract("testsuite-many-failures") { ctx =>
			val sb = ctx.sandbox()
			sb.sbtPrints(Fixtures.manyTestFailures(ctx.fixture("test-fail"), 3000), exit = 1)
			sb.run("testsuite", s"$MainPkg.StdSelfTestFailingSpec").exit(1).has("failing tests:").has("more failing tests").has("Failed: Total 7")
		},
		contract("testsuite-compile-error") { ctx =>
			// the tests did not even compile - that is a failure, and the reason must be visible
			val sb = ctx.sandbox()
			sb.sbtReplays("test-compile-error", exit = 1)
			sb.run("testsuite", SuiteA).exitNot(0).has("StdSelfTestBrokenSpec.scala:7:15").has("Not found: noSuchValueAnywhere")
		},
		contract("testsuite-test-filter") { ctx =>
			given Ctx = ctx
			val sb = ctx.sandbox()
			sb.sbtReplays("test-pass-seq")
			val dump = sb.root.resolve("filtered.log")
			sb.run("testsuite", "--test", "*onInit behaviors*", SuiteA, "--seq", "--dump", dump.toString).exit(0).has("Passed: Total 26")
			sbtRan(sb, s"set Test / parallelExecution := false; testOnly $SuiteA -- --test-only \"*.*onInit behaviors*\"")
			ctx.check(Files.readString(dump).contains("welcome to sbt"), "a filtered run writes its full log")
		},
		contract("testsuite-test-no-match") { ctx =>
			val sb = ctx.sandbox()
			sb.sbtReplays("test-no-match")
			sb.run("testsuite", SuiteA, "--test", "unknown test").exit(1).has("No tests ran for --test 'unknown test'")
		},
		contract("testsuite-test-invalid") { ctx =>
			given Ctx = ctx
			val sb = ctx.sandbox()
			sb.run("testsuite", SuiteA, "--test").exit(1).has("Missing the pattern")
			sb.run("testsuite", "--test", "--seq", SuiteA).exit(1).has("Missing the pattern")
			sb.run("testsuite", "--test", "abc", "--all").exit(1).has("not --all")
			sb.run("testsuite", SuiteA, "--test", "one", "--test", "two").exit(1).has("only once")
			sbtNotRun(sb)
		},
		contract("testsuite-no-match") { ctx =>
			val sb = ctx.sandbox()
			sb.sbtReplays("test-no-match")
			sb.run("testsuite", s"$MainPkg.NoSuchSpecAtAll").exit(0).has("Passed: Total 0, Failed 0, Errors 0, Passed 0")
		}
	)

	// ====================================================================== probe

	private val Snippet = "class StdSelfTestProbe { }\n"

	/** The probe put exactly one file - in the given package, with the snippet - where sbt could see it. */
	private def probeSeen(sb: Sandbox, pkg: String, snippet: String)(using ctx: Ctx): Unit =
		sb.probesSeenBySbt match {
			case List(probe) =>
				val dir = s"src/main/scala/${pkg.replace('.', '/')}/"
				ctx.check(probe.path.startsWith(dir + "ProbeTmp") && probe.path.endsWith(".scala"), s"probe file: want $dir/ProbeTmp*.scala, got ${probe.path}")
				ctx.same(probe.content, s"package $pkg\n\n$snippet", "probe file content")
			case probes => ctx.fail(s"probe files seen by sbt: want 1, got ${probes.map(_.path)}")
		}

	private val probe = List(
		contract("probe-stdin") { ctx =>
			given Ctx = ctx
			val sb = ctx.sandbox()
			sb.sbtReplays("compile-only-ok")
			sb.runWith("probe", Nil, stdin = Snippet).exit(0).has("[probe] compiled cleanly")
			sbtRan(sb, "compile")
			probeSeen(sb, MainPkg, Snippet)
			sb.noProbeLeft()
		},
		contract("probe-package") { ctx =>
			given Ctx = ctx
			val sb = ctx.sandbox()
			sb.sbtReplays("compile-only-ok")
			sb.runWith("probe", List("-p", s"$MainPkg.actors"), stdin = Snippet).exit(0).has("[probe] compiled cleanly")
			probeSeen(sb, s"$MainPkg.actors", Snippet)
			sb.noProbeLeft()
		},
		contract("probe-new-package") { ctx =>
			given Ctx = ctx
			val sb = ctx.sandbox()
			sb.sbtReplays("compile-only-ok")
			sb.runWith("probe", List("-p", s"$MainPkg.brandnew.deeper"), stdin = Snippet).exit(0)
			probeSeen(sb, s"$MainPkg.brandnew.deeper", Snippet)
			sb.noProbeLeft()
		},
		contract("probe-file") { ctx =>
			given Ctx = ctx
			val sb = ctx.sandbox()
			sb.sbtReplays("compile-only-ok")
			val snippet = "class FromAFile {\n\tdef x: Int = 1\n}\n"
			val file = sb.write("snippet.txt", snippet)
			sb.run("probe", "-f", file.toString, "-p", s"$MainPkg.priv").exit(0).has("[probe] compiled cleanly")
			probeSeen(sb, s"$MainPkg.priv", snippet)
			sb.noProbeLeft()
		},
		contract("probe-error") { ctx =>
			val sb = ctx.sandbox()
			sb.sbtReplays("probe-error", exit = 1)
			sb.runWith("probe", List("-p", s"$MainPkg.actors"), stdin = Snippet).exit(1)
				.has("Not Found Error")
				.has("value onBeatNoSuchMethod is not a member of")
				.has("one error found")
				.lacks("compiled cleanly")
			sb.noProbeLeft()
		},
		contract("probe-warning") { ctx =>
			val sb = ctx.sandbox()
			sb.sbtReplays("probe-warning")
			sb.runWith("probe", List("-p", s"$MainPkg.actors"), stdin = Snippet).exit(0)
				.has("Unused Symbol Warning").has("unused import").has("one warning found").has("[probe] compiled cleanly")
			sb.noProbeLeft()
		},
		contract("probe-many-errors") { ctx =>
			val sb = ctx.sandbox()
			sb.sbtPrints(Fixtures.manyErrors(ctx.fixture("compile-3-errors"), List(("Elsewhere.scala", 120))), exit = 1)
			sb.runWith("probe", Nil, stdin = Snippet).exit(1).lacks("compiled cleanly")
			sb.noProbeLeft()
		},
		contract("probe-sbt-error") { ctx =>
			val sb = ctx.sandbox()
			sb.sbtReplays("sbt-bad-command", exit = 1)
			sb.runWith("probe", Nil, stdin = Snippet).exit(1).lacks("compiled cleanly")
			sb.noProbeLeft()
		},
		contract("probe-unknown-option") { ctx =>
			given Ctx = ctx
			val sb = ctx.sandbox()
			sb.runWith("probe", List("--frobnicate"), stdin = Snippet).exit(1).has("Unknown option: --frobnicate")
			sbtNotRun(sb)
			sb.noProbeLeft()
		}
	)

	// ====================================================================== smoke

	private val SmokeFile = s"$MainDir/actors/StdSmoke.scala"
	private val SmokeTask = s"runMain $MainPkg.actors.StdSmoke"

	private def withSmoke(ctx: Ctx): Sandbox = {
		val sb = ctx.sandbox()
		sb.write(SmokeFile, s"package $MainPkg.actors\n\nobject StdSmoke {\n\tdef main(args: Array[String]): Unit = println(\"SMOKE OK\")\n}\n")
		sb
	}

	private val smoke = List(
		contract("smoke-usage") { ctx =>
			given Ctx = ctx
			val sb = ctx.sandbox()
			sb.run("smoke").exit(1).has("Usage: tools/smoke")
			sbtNotRun(sb)
		},
		contract("smoke-unknown-option") { ctx =>
			given Ctx = ctx
			val sb = withSmoke(ctx)
			sb.run("smoke", "-x", "StdSmoke").exit(1).has("Unknown option: -x")
			sbtNotRun(sb)
			sb.present(SmokeFile)
		},
		contract("smoke-not-found") { ctx =>
			given Ctx = ctx
			val sb = ctx.sandbox()
			sb.run("smoke", "NoSuchSmoke").exit(1).has("No NoSuchSmoke.scala found under src/main/scala")
			sbtNotRun(sb)
		},
		contract("smoke-ok") { ctx =>
			given Ctx = ctx
			val sb = withSmoke(ctx)
			sb.sbtReplays("run-smoke-ok")
			sb.run("smoke", "StdSmoke").exit(0)
				.has("PASS first").has("PASS second").has("SMOKE OK")
				.lacks("some diagnostics of the library")     // only the harness lines, unless -v
				.lacks("did not run")
			sbtRan(sb, SmokeTask)
			sb.absent(SmokeFile)
		},
		contract("smoke-keep") { ctx =>
			val sb = withSmoke(ctx)
			sb.sbtReplays("run-smoke-ok")
			sb.run("smoke", "-k", "StdSmoke").exit(0).has("SMOKE OK")
			sb.present(SmokeFile)
		},
		contract("smoke-verbose") { ctx =>
			val sb = withSmoke(ctx)
			sb.sbtReplays("run-smoke-ok")
			sb.run("smoke", "-v", "StdSmoke").exit(0)
				.has("some diagnostics of the library").has("PASS first").has("SMOKE OK").has("welcome to sbt")
			sb.absent(SmokeFile)
		},
		contract("smoke-failed") { ctx =>
			val sb = withSmoke(ctx)
			sb.sbtReplays("run-smoke-failed")
			sb.run("smoke", "StdSmoke").exit(1).has("PASS first").has("FAIL second").has("SMOKE FAILED: second")
			sb.absent(SmokeFile)       // it ran, so it is deleted - failed or not
		},
		contract("smoke-failed-keep") { ctx =>
			val sb = withSmoke(ctx)
			sb.sbtReplays("run-smoke-failed")
			sb.run("smoke", "-k", "StdSmoke").exit(1).has("SMOKE FAILED: second")
			sb.present(SmokeFile)
		},
		contract("smoke-compile-error") { ctx =>
			val sb = withSmoke(ctx)
			sb.sbtReplays("run-smoke-compile-error", exit = 1)
			sb.run("smoke", "StdSmoke").exit(1)
				.has("did not run").has(SmokeFile)
				.has("Not found: thisMethodDoesNotExistAtAll")
			sb.present(SmokeFile)      // a typo must not cost the whole smoke
		},
		contract("smoke-crash") { ctx =>
			val sb = withSmoke(ctx)
			sb.sbtReplays("run-smoke-crash", exit = 1)
			sb.run("smoke", "StdSmoke").exit(1)
				.has("PASS first").has("java.lang.IllegalStateException: crashed in the middle")
				.has("nonzero exit code returned from runner").lacks("did not run")
			sb.absent(SmokeFile)       // it ran - and crashed
		},
		contract("smoke-chatty") { ctx =>
			// a smoke which prints a lot between its checks still ran, and still passed
			val sb = withSmoke(ctx)
			sb.sbtPrints(Fixtures.chattySmoke(ctx.fixture("run-smoke-ok"), 5000))
			sb.run("smoke", "StdSmoke").exit(0).has("PASS first").has("SMOKE OK").lacks("did not run")
			sb.absent(SmokeFile)
		},
		contract("smoke-main-class-not-found") { ctx =>
			// the package of the file does not match its directory: nothing ran, so the file stays
			val sb = withSmoke(ctx)
			sb.sbtReplays("run-no-main", exit = 1)
			sb.run("smoke", "StdSmoke").exit(1).has("Could not find or load main class")
			sb.present(SmokeFile)
		}
	)

	// ====================================================================== mk-smoke

	private def mkSmoke(flavor: Option[String], pkg: String, dir: String)(extra: (String, Ctx) => Unit): Ctx => Unit = { ctx =>
		given Ctx = ctx
		val sb = ctx.sandbox()
		val name = "StdMade"
		val file = s"$dir/$name.scala"
		sb.runWith("mk-smoke", name :: flavor.toList).exit(0)
			.has(s"created: ${sb.root}/$file")
			.has(s"tools/smoke $name")
		sbtNotRun(sb)
		sb.present(file)
		if (sb.exists(file)) {
			val text = sb.read(file)
			ctx.check(text.startsWith(s"package $pkg\n"), s"the smoke is not in the package $pkg")
			ctx.check(text.contains(s"\nobject $name {\n"), s"the smoke does not define the object $name")
			ctx.check(text.contains("TEMPORARY"), "the smoke is not marked as temporary")
			ctx.check(text.contains("\n\tdef main(args: Array[String]): Unit = {\n"), "no main method, or not indented with a tab")
			ctx.check(text.contains("println(\"PASS \" + name)") && text.contains("println(\"FAIL \" + name)"), "no PASS/FAIL harness")
			ctx.check(text.contains("println(\"SMOKE OK\")") && text.contains("println(\"SMOKE FAILED: \""), "no SMOKE verdict")
			ctx.check(text.contains("// TODO"), "no TODO marker for the checks")
			ctx.check(text.endsWith("}\n"), "the smoke does not end with a closing brace and a newline")
			ctx.check(!text.contains("@") && !text.contains("$"), "an unreplaced placeholder in the smoke")
			extra(text, ctx)
		}
	}

	private val mkSmokeCases = List(
		contract("mk-smoke-main")(mkSmoke(Some("main"), MainPkg, MainDir) { (text, ctx) =>
			ctx.check(text.contains("def waitFor(cond: => Boolean, ms: Long = 5000): Boolean"), "no waitFor helper")
			ctx.check(text.contains("implicit val ec: ExecutionContext = ExecutionContext.global"), "no execution context")
		}),
		contract("mk-smoke-default-flavor")(mkSmoke(None, MainPkg, MainDir) { (text, ctx) =>
			ctx.check(text.contains("def waitFor(cond: => Boolean, ms: Long = 5000): Boolean"), "no waitFor helper")
		}),
		contract("mk-smoke-actors")(mkSmoke(Some("actors"), s"$MainPkg.actors", s"$MainDir/actors") { (text, ctx) =>
			ctx.check(text.contains(s"import $MainPkg.actors.SystemMsg.*"), "no SystemMsg import")
			ctx.check(text.contains("query actors BEFORE closing them"), "the lesson about closed actors is missing")
			ctx.check(text.contains("def waitFor(cond: => Boolean, ms: Long = 5000): Boolean"), "no waitFor helper")
		}),
		contract("mk-smoke-priv")(mkSmoke(Some("priv"), s"$MainPkg.priv", s"$MainDir/priv") { (text, ctx) =>
			ctx.check(text.contains("BehaviorRegistry"), "the hint about priv classes is missing")
		}),
		contract("mk-smoke-stress")(mkSmoke(Some("stress"), MainPkg, MainDir) { (text, ctx) =>
			ctx.check(text.contains("new Thread(() => {"), "no thread skeleton")
			ctx.check(text.contains("all.foreach(_.join())"), "the threads are not joined")
			ctx.check(text.contains("a Thread lambda must end with `()`"), "the lessons are missing")
			ctx.check(text.contains("check(\"no exceptions during the storm\")(errors.isEmpty)"), "no check of the collected exceptions")
		}),
		contract("mk-smoke-duplicate") { ctx =>
			val sb = ctx.sandbox()
			val file = s"$MainDir/StdDup.scala"
			sb.run("mk-smoke", "StdDup", "main").exit(0)
			sb.write(file, "// edited by the user\n")
			sb.run("mk-smoke", "StdDup", "main").exit(1).has("already exists")
			ctx.same(sb.read(file), "// edited by the user\n", "the existing smoke file")
		},
		contract("mk-smoke-unknown-flavor") { ctx =>
			val sb = ctx.sandbox()
			sb.run("mk-smoke", "StdOdd", "bogus").exit(1).has("Unknown flavor: bogus")
			sb.absent(s"$MainDir/StdOdd.scala")
		},
		contract("mk-smoke-no-name") { ctx =>
			val sb = ctx.sandbox()
			sb.run("mk-smoke").exitNot(0)
		}
	)

	// ====================================================================== git-guard

	/** The command was refused: nothing in the repository changed. */
	private def untouched(sb: Sandbox, stashes: Int = 1)(using ctx: Ctx): Unit = {
		ctx.same(sb.gitFile("tracked.txt"), Some("modified\n"), "the modified tracked file")
		ctx.same(sb.gitFile("untracked.txt"), Some("untracked\n"), "the untracked file")
		ctx.same(sb.stashCount, stashes, "the number of stashes")
	}

	private def refused(sb: Sandbox, args: String*): Run =
		sb.guard(args*).exit(2)
			.has(s"REFUSED: 'git ${args.mkString(" ")}'")
			.has(s"tools/git-guard --i-know ${args.mkString(" ")}")

	private val gitGuard = List(
		contract("git-guard-usage") { ctx =>
			val sb = ctx.sandbox()
			sb.initGitRepo()
			sb.guard().exit(1).has("Usage: tools/git-guard")
		},
		contract("git-guard-passes-safe-commands") { ctx =>
			given Ctx = ctx
			val sb = ctx.sandbox()
			sb.initGitRepo()
			sb.guard("status", "--short").exit(0).has(" M tracked.txt").has("?? untracked.txt")
			sb.guard("stash", "list").exit(0).has("a stash of somebody else")
			sb.guard("clean", "-n").exit(0).has("Would remove untracked.txt")
			sb.guard("reset", "--soft", "HEAD").exit(0)
			sb.guard("log", "--oneline").exit(0).has("init")
			untouched(sb)
			sb.guard("checkout", "-q", "-b", "another-branch").exit(0)
			sb.guard("branch", "--show-current").exit(0).has("another-branch")
		},
		contract("git-guard-exit-code") { ctx =>
			// the exit code of git itself comes through
			val sb = ctx.sandbox()
			sb.initGitRepo()
			sb.guard("show", "no-such-ref-at-all").exit(128)
		},
		contract("git-guard-refuses-stash") { ctx =>
			given Ctx = ctx
			val sb = ctx.sandbox()
			sb.initGitRepo()
			for (sub <- List("pop", "apply", "clear", "drop")) {
				refused(sb, "stash", sub)
					.has("STASHES IN THIS REPOSITORY").has("a stash of somebody else")
					.has("dirty files in the working tree: 2")
				untouched(sb)
			}
		},
		contract("git-guard-shows-empty-stash") { ctx =>
			given Ctx = ctx
			val sb = ctx.sandbox()
			sb.initGitRepo(withStash = false)
			refused(sb, "stash", "pop").has("stash list: (empty)").has("dirty files in the working tree: 2")
			untouched(sb, stashes = 0)
		},
		contract("git-guard-refuses-reset-hard") { ctx =>
			given Ctx = ctx
			val sb = ctx.sandbox()
			sb.initGitRepo()
			refused(sb, "reset", "--hard")
			refused(sb, "reset", "--hard", "HEAD")
			untouched(sb)
		},
		contract("git-guard-refuses-clean-force") { ctx =>
			given Ctx = ctx
			val sb = ctx.sandbox()
			sb.initGitRepo()
			refused(sb, "clean", "-f")
			refused(sb, "clean", "-fd")
			refused(sb, "clean", "--force")
			untouched(sb)
		},
		contract("git-guard-refuses-clean-force-combined") { ctx =>
			// the force flag is not always the first letter of the option
			given Ctx = ctx
			val sb = ctx.sandbox()
			sb.initGitRepo()
			refused(sb, "clean", "-df")
			refused(sb, "clean", "-xdf")
			refused(sb, "clean", "-d", "-x", "-f")
			untouched(sb)
		},
		contract("git-guard-refuses-checkout-of-files") { ctx =>
			given Ctx = ctx
			val sb = ctx.sandbox()
			sb.initGitRepo()
			refused(sb, "checkout", "--", "tracked.txt")
			refused(sb, "checkout", "HEAD", "--", "tracked.txt")
			untouched(sb)
		},
		contract("git-guard-refuses-restore-of-files") { ctx =>
			given Ctx = ctx
			val sb = ctx.sandbox()
			sb.initGitRepo()
			refused(sb, "restore", "--", "tracked.txt")
			untouched(sb)
		},
		contract("git-guard-i-know") { ctx =>
			// with --i-know the dangerous command runs - here it is safe to try, the repository is a throwaway
			val sb = ctx.sandbox()
			sb.initGitRepo()
			sb.guard("--i-know", "checkout", "--", "tracked.txt").exit(0)
			ctx.same(sb.gitFile("tracked.txt"), Some("committed\n"), "the tracked file after the forced checkout")
			sb.guard("--i-know", "clean", "-f").exit(0)
			ctx.same(sb.gitFile("untracked.txt"), None, "the untracked file after the forced clean")
			sb.guard("--i-know", "stash", "drop").exit(0)
			ctx.same(sb.stashCount, 0, "the number of stashes after the forced drop")
		}
	)

	// ====================================================================== the sbt timeout

	// The scripts give sbt a time limit (280 s by default). These cases need the limit to be
	// configurable - SCRIPTS_SBT_TIMEOUT, in seconds - or they would take minutes.
	private def slowSbt(sb: Sandbox, ctx: Ctx): Unit = sb.sbtPrints(ctx.fixture("compile-ok"), sleepSec = 60)
	private val ShortLimit = Map("SCRIPTS_SBT_TIMEOUT" -> "2")

	private val timeouts = List(
		contract("check-sbt-timeout") { ctx =>
			val sb = ctx.sandbox()
			slowSbt(sb, ctx)
			sb.runWith("check", Nil, extraEnv = ShortLimit).exit(124).has("timed out").lacks("compile (main + test): OK").within(30)
		},
		contract("testsuite-sbt-timeout") { ctx =>
			val sb = ctx.sandbox()
			slowSbt(sb, ctx)
			val dump = sb.root.resolve("partial.log")
			sb.runWith("testsuite", List("--all", "--dump", dump.toString), extraEnv = ShortLimit).exit(124).has("timed out").within(30)
			ctx.check(Files.exists(dump), "a timed-out run still writes the captured output")
		},
		contract("probe-sbt-timeout") { ctx =>
			val sb = ctx.sandbox()
			slowSbt(sb, ctx)
			sb.runWith("probe", Nil, stdin = Snippet, extraEnv = ShortLimit).exit(124).has("timed out").lacks("compiled cleanly").within(30)
			sb.noProbeLeft()
		},
		contract("smoke-sbt-timeout") { ctx =>
			val sb = withSmoke(ctx)
			slowSbt(sb, ctx)
			sb.runWith("smoke", List("StdSmoke"), extraEnv = ShortLimit).exit(124).has("timed out").within(30)
			sb.present(SmokeFile)      // nobody knows if it ran - keep it
		}
	)

	// ====================================================================== doc-refs

	/** A small source file with known line numbers: 3 makeWidget, 5 widgetCount, 7 answer. */
	private val ThingScala =
		"""package io.github.makingthematrix.signals3
		  |
		  |def makeWidget(): Int = 1
		  |
		  |def widgetCount(widgets: List[Int]): Int = widgets.length
		  |
		  |val answer = 42
		  |""".stripMargin

	private def withThing(sb: Sandbox): Unit = {
		sb.write(s"$MainDir/Thing.scala", ThingScala)
		sb.write("docs/Note.md", "See `makeWidget` (Thing.scala:3) and `widgetCount` (Thing.scala:5).\n")
	}

	private val docRefs = List(
		contract("doc-refs-ok") { ctx =>
			given Ctx = ctx
			val sb = ctx.sandbox()
			withThing(sb)
			sb.run("doc-refs").exit(0).has("doc refs: OK").has("2 refs in docs/Note.md")
			sbtNotRun(sb)
		},
		contract("doc-refs-multi-and-file-only") { ctx =>
			val sb = ctx.sandbox()
			withThing(sb)
			// several numbers after one file name, and a reference which names no symbol at all
			sb.write("docs/Pair.md", "Both makers (Thing.scala:3, 5), and the file itself: `Thing.scala:7`.\n")
			sb.run("doc-refs").exit(0).has("5 refs in")
			// a reference to the body of a helper, with the helper named - it sits next to its def
			sb.write("docs/Named.md", "The body of `makeWidget` (Thing.scala:4).\n")
			sb.run("doc-refs").exit(0)
		},
		contract("doc-refs-tools-source") { ctx =>
			given Ctx = ctx
			val sb = ctx.sandbox()
			sb.write("tools/src/Thing.scala", ThingScala)
			sb.write("docs/Tools.md", "See `makeWidget` (Thing.scala:3).\n")
			sb.run("doc-refs").exit(0).has("doc refs: OK").has("docs/Tools.md")
			sbtNotRun(sb)
		},
		contract("doc-refs-no-file") { ctx =>
			val sb = ctx.sandbox()
			withThing(sb)
			sb.write("docs/Bad.md", "Nothing here (Nope.scala:1).\n")
			sb.run("doc-refs").exit(1).has("doc refs: FAILED").has("docs/Bad.md:1: Nope.scala:1 - no file named Nope.scala")
		},
		contract("doc-refs-no-line") { ctx =>
			val sb = ctx.sandbox()
			withThing(sb)
			sb.write("docs/Bad.md", "Too far down (Thing.scala:99).\n")
			sb.run("doc-refs").exit(1).has("line 99 does not exist in").has("(the file has 7 lines)")
		},
		contract("doc-refs-stale-symbol") { ctx =>
			val sb = ctx.sandbox()
			withThing(sb)
			sb.write("docs/Bad.md", "The maker `makeWidget` (Thing.scala:7).\n")
			sb.run("doc-refs").exit(1).has("none of [makeWidget] is on line 7").has("1 of 3 refs are stale")
		},
		contract("doc-refs-loose") { ctx =>
			val sb = ctx.sandbox()
			withThing(sb)
			sb.write("docs/Bad.md", "The maker `makeWidget` (Thing.scala:7).\n")
			sb.run("doc-refs", "--loose").exit(0).has("doc refs: OK")
		},
		contract("doc-refs-selection") { ctx =>
			val sb = ctx.sandbox()
			withThing(sb)
			sb.write("docs/Bad.md", "The maker `makeWidget` (Thing.scala:7).\n")
			// the named files replace the default scan - the bad one is not looked at
			sb.run("doc-refs", "docs/Note.md").exit(0).has("doc refs: OK")
			sb.run("doc-refs", "docs/NotThere.md").exit(1).has("No such file")
		},
		contract("doc-refs-skips-code-blocks") { ctx =>
			val sb = ctx.sandbox()
			withThing(sb)
			// what a fenced code block holds is an example, not a live reference
			sb.write("docs/Example.md",
				"""Example output:
				  |```
				  |Note.md:49: Nope.scala:9 - none of [makeWidget] is on line 9 of Nope.scala
				  |```
				  |""".stripMargin)
			sb.run("doc-refs").exit(0).has("doc refs: OK").has("2 refs in")
		}
	)

	// ====================================================================== ab

	private val GitEnv = Map(
		"GIT_CONFIG_GLOBAL"   -> "/dev/null",
		"GIT_CONFIG_NOSYSTEM" -> "1",
		"GIT_AUTHOR_NAME"     -> "self-test",
		"GIT_AUTHOR_EMAIL"    -> "self-test@example.com",
		"GIT_COMMITTER_NAME"  -> "self-test",
		"GIT_COMMITTER_EMAIL" -> "self-test@example.com"
	)

	/** A git repository in the sandbox root with two commits, so that `HEAD~1` exists. */
	private def gitRepoIn(sb: Sandbox)(using ctx: Ctx): Unit = {
		def git(args: String*): Unit = {
			val r = Proc.run("git" +: args, sb.root, GitEnv)
			ctx.check(r.exit == 0, s"sandbox setup: git ${args.mkString(" ")} failed: ${r.out.trim}")
		}
		sb.write(s"$MainDir/V1.scala", "class V1\n")
		git("init", "-q")
		git("add", "-A")
		git("commit", "-q", "-m", "v1")
		sb.write(s"$MainDir/V2.scala", "class V2\n")
		git("add", "-A")
		git("commit", "-q", "-m", "v2")
	}

	private val ab = List(
		contract("ab-runs-both") { ctx =>
			given Ctx = ctx
			val sb = ctx.sandbox()
			gitRepoIn(sb)
			sb.sbtReplays("test-pass")
			sb.run("ab", "HEAD~1", SuiteA).exit(0)
				.has("=== the current working tree ===")
				.has("=== HEAD~1 (in a throwaway worktree) ===")
				.has("ab: the current tree PASSED, HEAD~1 PASSED")
				.has("Passed: Total")
			ctx.same(sb.sbtCalls.size, 2, "sbt calls: one per tree")
			val (here, there) = (sb.sbtCalls.head, sb.sbtCalls(1))
			ctx.same(here.cwd, sb.root.toString, "the current tree runs sbt in the repository")
			ctx.same(here.task, s"testOnly $SuiteA", "the task on the current tree")
			ctx.same(there.task, s"testOnly $SuiteA", "the task in the worktree")
			ctx.check(there.cwd != sb.root.toString, "the reference runs sbt in the worktree, not in the repository")
			ctx.check(!Files.exists(java.nio.file.Path.of(there.cwd)), "the worktree is removed after the run")
		},
		contract("ab-fails-when-a-side-fails") { ctx =>
			given Ctx = ctx
			val sb = ctx.sandbox()
			gitRepoIn(sb)
			sb.sbtReplays("test-fail", exit = 1)
			sb.run("ab", "HEAD~1", s"$MainPkg.StdSelfTestFailingSpec").exit(1)
				.has("ab: the current tree FAILED, HEAD~1 FAILED")
			ctx.same(sb.sbtCalls.size, 2, "sbt calls: one per tree")
			ctx.check(!Files.exists(java.nio.file.Path.of(sb.sbtCalls(1).cwd)), "the worktree is removed after a failure")
		},
		contract("ab-bad-ref") { ctx =>
			given Ctx = ctx
			val sb = ctx.sandbox()
			gitRepoIn(sb)
			sb.run("ab", "nosuchref", SuiteA).exit(1).has("Unknown git reference: nosuchref")
			sbtNotRun(sb)
		},
		contract("ab-usage") { ctx =>
			given Ctx = ctx
			val sb = ctx.sandbox()
			gitRepoIn(sb)
			sb.run("ab", "HEAD~1").exit(1).has("at least one suite name")
			sb.run("ab", "--dump", "out.txt", "HEAD~1", SuiteA).exit(1).has("no --dump")
			sb.run("ab", "--all", "HEAD~1", "--all").exit(1).has("before the git reference")
			sbtNotRun(sb)
		}
	)

	val cases: List[Case] = check ++ testsuite ++ probe ++ smoke ++ mkSmokeCases ++ gitGuard ++ timeouts ++ docRefs ++ ab
}
