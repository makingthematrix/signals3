# AGENTS.md

## Project Overview
This is a Scala project implementing a lightweight event streaming library.

## Repository Structure
- `src/main/scala/io/github/makingthematrix/signals3/`: Core implementation
- `src/main/scala/io/github/makingthematrix/signals3/actors`: The implementation of the Actor model
- `src/test/scala/io/github/makingthematrix/signals3/`: Unit tests
- `signals3-log4s/`: The optional log4s backend module (`io.github.makingthematrix.signals3.log4s.Log4sLogger`).
  It depends on the core project and on log4s, and is deliberately NOT aggregated into root, so the
  root commands and the scripts do not cover it - build and test it explicitly with `sbt signals3Log4s/test`.

## Development Workflow
1. Clone the repository: `git clone https://github.com/makingthematrix/signals3.git`.
2. Run tests always with `sbt testOnly` followed by a list of test classes that are directly related to the feature you work on.
3. Run the project: `sbt run`.

## Development Scripts

The `scripts/` folder contains small helpers for the everyday build loop around sbt. They are
described in `scripts/SPECS.md` - every option and exit code, and why they behave the way they
do. Read it before using or changing them. They need [Scala CLI](https://scala-cli.virtuslab.org).

- `scripts/check [--clean]` - compile the main and the test trees; error and warning counts.
  Use `--clean` before declaring a step done: only a clean compile reports every warning.
- `scripts/spec [--seq] [--dump FILE] (--all | <Suites...> [--test PATTERN])` - run all tests or
  selected suites. To isolate a test, use e.g. `scripts/spec '*ActorSystemSpec' --test '*tag query*'`;
  the filter fails if no tests run.
- `scripts/ab [--seq] [--all] <git-ref> <Suites...>` - run the suites on the current tree and on a
  git reference (a throwaway worktree) and report both verdicts - the way to prove a fix without
  hand-swapping files.
- `scripts/probe` - check how a snippet compiles inside the library, without touching the sources.
- `scripts/doc-refs [--loose] [<FILE.md>...]` - verify the `File.scala:NNN` references in the
  repository's markdown files against the sources. Run it after code edits which touch files a doc
  points into.
- `scripts/mk-smoke <Name>` and `scripts/smoke <Name>` - create and run a temporary main object.
- `scripts/git-guard <git args...>` - a gate in front of the git commands which can discard work.
- `scripts/self-test [--fast]` - the tests of the scripts; run it after any change in `scripts/`.

## Testing Notes

These are behaviors of the test infrastructure which have cost real debugging time before:

- sbt runs test suites in parallel threads of one JVM, and the `Behaviors` registry is global
  to that JVM. Test suites therefore share one registry: ids are globally unique, a `register*`
  for a taken id returns `false` without overwriting the original, and nothing unregisters
  automatically. In tests:
  - Assert on the `register*` result (`assert(Behaviors.registerF(...))`, or the `expectSuccessCF` /
    `expectFailureCF` helpers). Helpers that swallow results (`awaitCF`, `tryResult` discarded)
    hide registration failures.
  - Prefer ids unique to a test (e.g. `s"spec-<topic>"` with the test's subject in them) over
    reusing fixed ids like `"default"` across unrelated tests - a re-registration silently
    keeps the FIRST function.
  - Don't call `Behaviors.reset()` (or any registry-wide reset) in `afterEach` of one suite:
    while that suite runs in parallel with another, the reset wipes the registry of the whole
  JVM mid-flight for the other suite. The signature symptom is a mid-test `InvalidIdException`
  for an id the test just registered. To tell a real failure from a cross-suite interaction,
  run the suite alone (`scripts/spec <Suite>`), or several suites with `scripts/spec --seq`.
- `waitFor` and `awaitCF` in the test `Utils` return their result instead of asserting:
  wrap `waitFor` in `assert(...)`, or the test passes even when the expectation never arrives.
- To assert on the library's `println` diagnostics in a test: capture with `scala.Console.withOut` /
  `withErr`, not `System.setOut` - `Predef.println` goes through `scala.Console`, whose fallback
  caches `System.out` at class init, and sbt redirects `Console` anyway. The redirection is
  thread-local, so the logged code must run synchronously on the test thread (e.g. `actor.close()`
  instead of `actor ? Close`, which processes on the actor's beat thread). See the MEDIUM 3 test
  in `ActorSpec` for the working pattern.
- The same `scala.Console.withOut` captures **only** what goes through `scala.Console` (`Predef.println`,
  `Console.println`). A direct `System.out` write - e.g. `PrintlnLogger.print` - silently captures
  nothing, because `withOut` swaps `Console`'s internal stream and never touches `System.out`
  (in Scala 3 it does not even accept a `PrintWriter`). To test such code, intercept at the seam:
  a test subclass overriding the `print`/log method, like the `CapturingPrintlnLogger` of
  `PrintlnLoggerSpec`. `System.setOut` is process-global - under sbt's parallel suites it steals
  and loses the output of every other suite - and must not be used for capture.
- The `ClassTag` context bounds on `Actor`/`ActorImpl`/`ActorBuilder` propagate into test code:
  generic helpers that build actors need `(using ClassTag[Msg], ClassTag[State])` (auto-summoned
  at concrete call sites), and a lambda passed directly to `Behaviors.registerPF`/`registerTF`
  needs explicit type application (`registerPF[String, Int] { ... }`) - otherwise `State` is
  inferred arbitrarily from the pattern, the stored ClassTag does not match the actor's, and the
  behavior silently never runs.
- For a hierarchy-based actor protocol, build the child with the root type and send cases under
  that declared type (e.g. `actor.inquire[Shape](Circle(1), path)`). Use an unrelated protocol such
  as `String` for wrong-message tests. A subtype payload is valid; its inferred `ClassTag` isn't the root tag.
- Some tests use the persistent global registry deliberately; their order within a suite can
  matter. If removing or moving a test changes which tests fail in a suite, suspect registry
  pollution first before suspecting the production code.

## Coding Standards
- Never throw exceptions in production code, including inside future callbacks. Report failures
  through the API's error channel: for actor requests, return a failed `CloseableFuture` or fail the
  reply promise; for fire-and-forget messages, log the error with `Logger.error`.
- Use Scala 3 with braces syntax.
- Use standard Scala library and collections if possible.
- Try to re-use existing code and avoid duplicating functionality.

## AI-Specific Guidelines
- Read Scaladoc comments attached to every class and method.
- Always run `sbt test` before committing.
- Do not modify files in `target/`.
- Prefer functional programming patterns.
- Avoid modifying the `build.sbt` file unless necessary.
- Use `sbt` for all build tasks.
- Some unit tests deal with concurrency and can be flaky. If a unit test that is not directly related to the feature you work on fails, rerun it (but only once).

## Contacts
- Maintainer: [@makingthematrix](https://github.com/makingthematrix)