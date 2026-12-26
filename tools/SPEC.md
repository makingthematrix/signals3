---
id: development-tools
type: module-design
status: draft
title: Development tools
parent: signals3-architecture
tags: [spec-graph, tooling, scripts]
---

## Responsibility

`tools/` is the single home of the repository's development tooling. It contains two kinds of
command-line tools:

- the build-loop helpers, which run one sbt task or git command, read the result, and print a short
  verdict with a trustworthy exit code - so neither a person nor an agent has to read raw sbt output
  to know whether a step passed;
- `spec-graph`, the agent-facing command line over the repository's spec graph, which replaces the
  session tools the spec-graph workflow expects (`spec_search`, `spec_grep`, `spec_get`, `spec_graph`,
  `spec_create`, `spec_update`, `spec_delete`, `spec_validate`).

This document is the full contract of both: their options, exit codes, boundaries, and the reasoning
behind them. `architecture.md` is the shorter map of the everyday workflow.

## Boundary and layout

- The tools need [Scala CLI](https://scala-cli.virtuslab.org) on the `PATH`; the build-loop helpers
  also need `sbt` and `git`. They are not part of the sbt build: `build.sbt` does not know them, and
  the library does not depend on them.
- The files directly in `tools/` are launchers and hold no logic. The build-loop helpers are one
  Scala CLI project in `tools/src` (package `scripts`), with a main object per command. The spec-graph
  CLI is a separate Scala CLI project in `tools/spec-graph-src` (package `tools`); separate projects
  avoid collisions between their small shared classes and keep their dependencies independent.
- Captured sbt outputs for the build-loop self-test live in `tools/fixtures`. Each Scala CLI project
  keeps its build cache in its own `.scala-build` directory, which is git-ignored.
- The existing package names and `SCRIPTS_*` environment variables remain unchanged for compatibility;
  the public command paths are the `tools/` paths documented here.

## Build-loop helpers

### Boundary

- The helpers write only under `src/main/scala` (`probe`, `mk-smoke`; `smoke` deletes there) and to
  the file given to `check --dump` or `testsuite --dump`. The real-sbt cases of `self-test` also
  create and delete files under `src/test/scala`. `ab` checks a git reference out in a worktree under
  the system temporary directory and removes it after the run.
- `SCRIPTS_SBT_TIMEOUT` is the limit of one sbt run, in seconds (default: 280).
- `SCRIPTS_REPO_ROOT` is the repository the helpers work in. The launcher defaults it to the repository
  `tools/` belongs to; the self-test uses it to point a helper at a sandbox.
- `SCRIPTS_HOME` is the consolidated tools home (`<repository>/tools`), set by the launcher. The
  self-test uses it to find the launchers and `tools/fixtures`; its historical name is retained.

### Running the helpers

Run them from anywhere: `tools/check`, `tools/testsuite <Suite>`, and so on. A launcher starts its
main object with Scala CLI. The first run after a change to `tools/src` compiles the project (a few
seconds); later runs start in about half a second.

Every helper except `git-guard` prints its options with `--help`. `git-guard` passes `--help` on to
git, like any other argument; it prints its own usage when run without arguments.

### Rules shared by the helpers which run sbt

These hold for `check`, `testsuite`, `probe`, `smoke`, and `ab`.

- **Failure.** An sbt run failed if sbt exits with a non-zero code *or* logs a line starting with
  `[error]`.
- **Timeout.** A run which exceeds the limit is killed, with all its child processes, and the helper
  prints `TIMEOUT` and exits with 124. Nothing is concluded from the cut-off output.
- **Output.** sbt is run in batch mode with colors and the progress display off. ANSI sequences which
  still arrive (munit paints its report regardless) are removed, and carriage returns become line
  breaks, before anything is read.

### The helpers

#### check

`tools/check [--clean] [--dump FILE]`

Compiles the main and the test source trees and prints one summary line - `OK` or `FAILED`, the
number of errors, the number of warnings - followed by a per-file table of the errors and one of the
warnings, most first. On a failed compile, the first compiler error appears before the tables: its
file, line and column, source excerpt, and message. The full `-explain` appendix stays in the dump.
If sbt failed without a recognized compiler error, its error lines are printed instead.

- `--clean` cleans first. An incremental compile re-reports nothing for files it does not recompile,
  so only a clean run gives the true warning count.
- `--dump FILE` also saves the full sbt output.
- Exit code: 0 for `OK`, 1 for `FAILED` or a bad option, 124 for a timeout.

#### testsuite

`tools/testsuite [--seq] [--dump FILE] (--all | <SuiteName>... [--test PATTERN])`

Use `--all` to run `sbt test`, or give suite names or patterns such as
`'io.github.makingthematrix.signals3.actors.*'` for `sbt testOnly`. The two modes are mutually
exclusive. Both print one result line per suite, each failing test with its report block, and the
totals. A report block is the assertion with its source excerpt, and for a comparison failure the
expected and the obtained value with their diff; the stack-trace frames are dropped. At most 30
blocks are printed - the rest are counted, and `--dump FILE` holds everything.

- `--test PATTERN` filters by **test name within the selected suites**, not by suite name. Give the
  name as written in `test("…")`, or use `*` as a wildcard. Quote names with spaces and patterns with
  wildcards so the shell passes one argument. For example:
  ```sh
  tools/testsuite '*InitializableSpec' --test 'initialize runs the onInit behaviors exactly once'
  tools/testsuite '*InitializableSpec' --test '*onInit behaviors*'
  ```
  All matching tests run. A filtered run that executes zero tests fails, even if no suite matched or
  all matches were ignored. Use `--seq` and `--dump` as usual; `--test` cannot accompany `--all`.
- `--dump FILE` writes the full normalized sbt output from the same run, without expanding the
  terminal report. It overwrites the file on success or failure; on timeout it saves what was captured.
- `--seq` runs the suites one after another instead of in parallel threads. The suites share the
  JVM-global `Behaviors` registry, so this takes cross-suite interference off the table when a failure
  is being debugged.
- If the tests did not get to run - they do not compile, or sbt failed earlier - the helper prints
  sbt's errors and fails.
- munit's output-mode flags (such as `-o fail`) must not be passed through: they make every suite
  report 0 tests.
- Exit code: 0 on success (an **unfiltered** no-match still succeeds), 1 on failure, 124 on timeout.

#### ab

`tools/ab [--seq] [--test PATTERN] [--all] <git-ref> <SuiteName...>`

Runs the given suites twice - once on the current working tree, once on the git reference, checked out
in a throwaway worktree under the system temporary directory - and reports both verdicts, each with
the full `testsuite` report of its side. The way to prove a change without hand-swapping files:
`tools/ab <ref-before-the-fix> <Suites>` should show the reference failing and the current tree passing.

- The options mean what they mean for `testsuite`, on both sides. `--dump` is rejected: both reports
  are printed in full.
- The reference is verified (`git rev-parse`) before anything runs; the worktree is added with
  `--detach`, and removed after the run whatever the outcome. If the removal fails, the path is printed
  with the command to remove it by hand.
- The worktree build is cold - no `target/` is shared - so its side recompiles everything and takes
  longer.
- Exit code: 0 if both sides passed, 1 if a side failed or the usage was wrong, 124 if a side timed out.

#### probe

`tools/probe [-p <package>] [-f <file>]`

Answers "how does this snippet compile inside the library?" without touching the sources. It writes
the snippet - from the standard input, or from `-f <file>` - into a temporary file in the main source
tree, under the package given with `-p` (default: the root package of the library), runs `sbt compile`,
prints the diagnostics of the snippet and the compiler's summary, and removes the file again, whatever
the result.

- The snippet is a block of top-level definitions in the braces syntax, without a package clause.
- A successful probe ends with `[probe] compiled cleanly`.
- Exit code: 0 if it compiled (warnings allowed), 1 otherwise, 124 for a timeout.

#### doc-refs

`tools/doc-refs [--loose] [<FILE.md>...]`

Checks the `File.scala:NNN` references in the markdown files of the repository against the sources.
Run it after a code edit which touches files a doc points into, and before committing a doc: it turns
the manual line-by-line drift review into one command. No sbt is run.

- Every reference must hold: the file exists under `src/main/scala`, `src/test/scala`, or `tools/src`
  (by name, wherever in the tree); the line exists in it; and unless `--loose` is given, one of the
  identifiers named on the doc line (in its backticked spans) appears on the referenced line or next
  to it - a reference usually points into the middle of a statement, and a doc line without identifiers,
  or one which names only the file, makes no claim about the content.
- A stale reference is reported with the content of the line it points at.
- Without file arguments every `.md` file of the repository is checked (the hidden directories and
  `target/` are skipped); with arguments only the named files are. What a fenced code block holds is
  not checked - an example is not a live reference.
- Exit code: 0 if every reference is valid, 1 if one is stale or the usage was wrong.

#### test-scope

`tools/test-scope [--seq] [--all] [<file>...]`

Maps the changed files to the test suites which cover them, so a test run can be scoped to what the
change can break instead of running the full suite. Without file arguments it asks git for the changed
files (`git diff --name-only HEAD`); with arguments it uses those. No sbt is run.

- The mapping is name-based: a main source `Foo.scala` is covered by `FooSpec.scala` in the same
  package when that spec exists, and by the whole package (`pkg.*`) when it does not. A package
  pattern subsumes the individual specs of the same package - if any changed file in a package lacks
  a direct spec, the package pattern covers them all.
- A changed test file `FooSpec.scala` runs its own spec. A changed non-spec test file (a helper such
  as `Utils.scala`) falls back to its package pattern.
- A change outside the source trees (`build.sbt`, `tools/`, a `.md` file) cannot be scoped to a suite;
  it is listed separately and the printed command becomes `tools/testsuite --all`.
- `--seq` adds `--seq` to the printed `testsuite` command. `--all` also prints the full-suite command
  as an alternative when the scoped command would suffice.
- Exit code: 0 always (the tool advises, it does not run tests), 1 for a bad option.

#### mk-smoke

`tools/mk-smoke <Name> [main|actors|priv|stress]`

Creates `<Name>.scala` in the main source tree: a temporary main object with a small harness
(`check(name)(condition)` prints `PASS`/`FAIL`, the main ends with `SMOKE OK` or `SMOKE FAILED`) and a
`TODO` where the checks go. A smoke is the way to verify a change when the test suite can't run, e.g.
in the middle of a refactoring.

- The flavor chooses the package and the skeleton: `main` (the default) and `stress` go to the root
  package, `actors` and `priv` to those packages. `stress` is a skeleton of mutating and reading
  threads for concurrency checks.
- It refuses to overwrite an existing file.
- Exit code: 0 if the file was created, 1 otherwise.

#### smoke

`tools/smoke [-k] [-v] <Name>`

Finds `<Name>.scala` under `src/main/scala`, runs its object with `sbt runMain`, prints the
`PASS`/`FAIL`/`SMOKE` lines and any error lines, and then deletes the file - but only if the main
actually ran. After a compile failure the file stays, so a typo does not cost the smoke.

- `-k` keeps the file in every case.
- `-v` prints the full sbt output - the way to see what the library itself printed.
- Exit code: 0 only if the smoke ran, printed `SMOKE OK`, and sbt succeeded; 1 otherwise; 124 for a
  timeout (the file is kept).

#### git-guard

`tools/git-guard [--i-know] <git args...>`

A gate in front of the git commands which can discard uncommitted work or act on a stash left by
someone else. For those it prints the stash list and the number of dirty files, and refuses to run.
Every other command goes straight to git, and git's exit code comes back.

- Refused: `stash pop|apply|clear|drop`; `reset --hard`; `clean` with the force flag in any form
  (`-f`, `-df`, `--force`); `checkout` and `restore` with `--`.
- `--i-know`, as the first argument, runs the command anyway.
- Exit code: 2 for a refusal, 1 for no arguments, otherwise git's.

#### session-tag

`tools/session-tag <command> <FILE.md> [SESSION_ID]`

Reads, checks, and writes the vibe session hashtag at the top of a task document. The hashtag is
the session ID used in `vibe --continue <hashtag>`; it sits in an HTML comment on the first line:
`<!-- vibe-session: <id> -->`. Implements the session continuity rule from AGENTS.md as one command.

- `show <FILE.md>` - print the stored hashtag. Exit 0 if present, 2 if none.
- `check <FILE.md> [ID]` - compare the stored hashtag with the current (or given) session ID.
  Exit 0 on match, 1 on mismatch (prints a reminder to ask the user), 2 when the file has no hashtag.
- `set <FILE.md> [ID]` - write the current (or given) session ID as the hashtag, replacing an
  existing one or inserting a new first line. Exit 0 on success.
- Without `[ID]`, the current session is detected by finding the most recently modified `meta.json`
  under `~/.vibe/logs/session/unified/` whose `origin_directory` matches the working directory.
- No sbt is run.
- Exit code: 0 for match/success, 1 for mismatch, 2 for no hashtag or usage error.

#### self-test

`tools/self-test [--fast] [case...]`

The test suite of the build-loop helpers. Run it after any change in `tools/` which affects them.

| Kind | What a case does | Cases | Time |
|---|---|---|---|
| internal | Calls the functions the helpers are built from, in-process | 18 | milliseconds |
| contract | Runs a helper as a command in a throwaway sandbox, with a fake sbt which replays an output captured from the real one | 83 | about 30 s together |
| e2e | Runs a helper with the real sbt in the repository | 13 | about a minute |

(The counts are as of this writing; the times were measured on one machine.)

- `--fast` leaves the e2e cases out; `--e2e` runs only them; `--list` prints the case names. Cases can
  be named: `tools/self-test check-ok e2e-probe-neg`.
- `--copy-scripts` copies the launchers and the build-loop project into each sandbox, excluding
  generated Scala CLI state, and unsets `SCRIPTS_HOME` and `SCRIPTS_REPO_ROOT`. The copied launchers
  must find the sandbox repository from their own location. The historical option name is retained.
- The e2e cases create and delete files under `src/`, so they are refused when `src/` has uncommitted
  changes. `--force` overrides that.
- The captured sbt outputs are in `tools/fixtures`. When sbt or the compiler changes what it prints, a
  fixture is captured again from a real run, never edited by hand.
- A new behavior of a helper gets a contract case.
- Exit code: 0 if every case passed, 1 if one failed or was unknown, 2 for a refusal or a bad option.

### Decisions

- **Scala, not shell.** The earlier bash versions judged an sbt run with `printf "$OUT" | grep -q`
  under `set -o pipefail`. With an output larger than a pipe buffer `grep` exits at its first match,
  `printf` dies on the closed pipe, and the pipeline counts as "no match" - a failed compile was
  reported as `OK`. A verdict is now computed from a string in memory.
- **Launchers, not Scala CLI shebang scripts.** With Scala 3.9.0 the wrapper which Scala CLI 1.10.1
  generates around a script prints compiler warnings on every run; plain main objects do not.
- **Exit code and error lines, both.** The log alone let failures through (see the first point); the
  exit code alone would if sbt were wrapped by something which loses it.
- **A timeout is an outcome of its own.** The bash versions read whatever a killed sbt had printed so
  far, found no error in it, and reported success.
- **Diagnostics are counted from their header lines**, not from the compiler's summary, which spells
  small numbers out ("three errors found"). A header without an `[Exxx]` code counts too: feature
  warnings have none.
- **A smoke "ran" if sbt announced it** (`running ...`) and the JVM found the main class. Harness text
  anywhere in the output is not proof: a compile error on a harness line quotes that line.
- **git-guard reads the arguments one by one**, as git receives them. Matching the whole command line
  as a string missed `clean -df` and `checkout -- <file>`.
- **The tests replay captured sbt output.** The large-output failure and the `--i-know` path of
  git-guard can't be exercised quickly or safely with the real sbt and the real repository. The e2e
  cases exist to show that the captures still match what sbt prints.

### Known limits

- The doc-refs symbol check is a heuristic: a reference which drifted onto a neighboring line can pass
  as valid if a named identifier sits near it, and the line-existence check alone says nothing about
  whether the reference still means what the doc says. It catches the common case - a code edit
  shifting or replacing what a doc points at - it does not prove the doc.
- Doc-refs indexes source files by basename and searches `tools/src`, not `tools/spec-graph-src`: both
  projects contain files such as `Env.scala`, and an unqualified reference between them would be
  ambiguous.
- git-guard covers only the forms listed above. `git restore <file>` and `git checkout <file>` without
  `--` discard changes too, and pass.
- The error and warning counts depend on the header format of the Scala 3 compiler as sbt prints it.
  If that format changes, the counts drop to zero; the `OK`/`FAILED` verdict does not depend on them.
- If two files under `src/main/scala` are called `<Name>.scala`, `smoke` takes the first by path.

## Spec-graph CLI

### Boundary

- **Owns:** argument parsing, vocabulary checks, and result formatting for the eight subcommands.
- **Public surface:** `tools/spec-graph` (run from the repo root; `--root DIR` overrides the project
  root). `scala-cli test tools/spec-graph-src` runs its tests.
- **Allowed deps:** `tools/spec-graph-src/core/` and SnakeYAML (`org.yaml:snakeyaml`).
- **Forbidden:** editing spec prose; reaching into `tools/spec-graph-src/core/` leaf files from the
  CLI; any dependency of the library on the tools - the sbt build does not know them.
- The spec root is the current directory; `--root DIR` overrides it. Run without arguments or with
  `help` for the command summary.

### Provenance

`tools/spec-graph-src/core/` is a Scala port of `makingthematrix.github.io/tools/core/`, itself a
verbatim port of ThinkRail's spec-graph core. The port was verified command by command against the
TypeScript original - on fixture trees and on the github.io corpus - comparing outputs, exit codes,
and written file bytes. Sync from upstream by re-porting the changed files and re-running those parity
checks.

Deviations from the original, all deliberate:

- The ignored directories add this repository's build directories (`target`, `.idea`, `.scala-build`,
  `out`, `.bloop`, `.metals`) to the upstream list.
- The index scans once per command; the original's mtime/size cache only ever served repeated scans
  inside one command.
- Reading happens at the YAML node level, so scalars keep their raw text; duplicate scalar keys are
  rejected explicitly at every mapping depth, including mappings in sequences and updates, like the
  npm reader. Recursive aliases are tracked by node identity so validation terminates.
- Written values that YAML 1.1 resolves as non-strings (`yes`, `123`, ...) are quoted (`'yes'`) where
  the original emits them plain, and values that cannot be plain scalars get single quotes where the
  original uses double quotes. Both round-trip identically.
- Sequence items that are collections are skipped where the original stringifies them.
- Argument-parse errors print a clean `Error: <reason>` line; the original's catch misses Node's
  `ERR_PARSE_ARGS_*` codes and crashes with a stack trace on unknown options and missing values.
- Regex errors keep the `Invalid search pattern:` prefix; the inner wording is Java's, not JavaScript's.
- The Windows drive-syntax path check is dropped; an invalid path is refused with
  `Invalid path: <path>`.
- Most tests run in-process with captured streams instead of spawning a process per case. Two process
  smoke tests also invoke the real `tools/spec-graph` launcher for help/error exits and a disposable
  create/get round trip, with timeouts and cleanup.

### Invariants

- Errors print `Error: <reason>` to stderr and exit 1; success prints the command's text and exits 0.
- A subcommand's first `--` ends option processing; every later argument is positional, including
  another `--`. Global `--root` handling is unchanged.
- Numeric options accept JavaScript's finite integral `Number` forms (decimal, exponent, and unsigned
  hexadecimal, binary, and octal). Limits keep their original caps, and graph depths accept large
  integral doubles without narrowing overflow and print JavaScript-style labels.
- Tests (`tools/spec-graph-src/test/`, munit) run the CLI against disposable temporary fixtures and
  never touch this repository's real specs.
- `grep` keeps the upstream paging contract: `--offset` is a zero-based safe-integer match offset (at
  most `2^53 - 1`), and the result names the next offset only when more matches exist.
- `search` matches words, not meaning: BM25 ranking with prefix expansion and reciprocal-rank fusion
  of several phrasings, as in the original.
- The eight subcommands keep the original tool's parameters, output text, and error behavior, so the
  `.vibe/spec-graph` skill's instructions transfer as-is; the skill's prose is never edited.
