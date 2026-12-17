---
id: dev-scripts
type: module-design
status: draft
title: Development scripts
tags: [scripts, tooling]
---

## Responsibility

Small command-line helpers for the everyday build loop around sbt. Each one runs a single sbt task
(or git command), reads the result, and prints a short verdict with an exit code which can be
trusted - so neither a person nor an agent has to read raw sbt output to know if a step passed.

## Boundary

- The scripts need `scala-cli`, `sbt`, and `git` on the `PATH`. They have no library dependencies
  and are not part of the sbt build: `build.sbt` does not know them, and the library does not
  depend on them.
- They write only under `src/main/scala` (`probe`, `mk-smoke`; `smoke` deletes there) and to the
  file given to `check --dump` or `spec --dump`. The real-sbt cases of `self-test` also create and delete files
  under `src/test/scala`. `ab` checks a git reference out in a worktree under the system
  temporary directory and removes it after the run. Scala CLI keeps its build cache in `scripts/src/.scala-build`, which
  is git-ignored.
- `scripts/src` is one Scala CLI project with a main object per script. The files directly in
  `scripts/` are launchers and hold no logic.

## Running the scripts

Run them from anywhere: `scripts/check`, `scripts/spec <Suite>`, and so on. A launcher starts its
main object with Scala CLI. The first run after a change to `scripts/src` compiles the project
(a few seconds); later runs start in about half a second.

Every script except `git-guard` prints its options with `--help`. `git-guard` passes `--help` on
to git, like any other argument; it prints its own usage when run without arguments.

Environment variables:

| Variable | Meaning |
|---|---|
| `SCRIPTS_SBT_TIMEOUT` | The limit of one sbt run, in seconds. Default: 280. |
| `SCRIPTS_REPO_ROOT` | The repository the scripts work in. Default: the one `scripts/` belongs to. The self-test uses it to point a script at a sandbox. |

## Rules shared by the scripts which run sbt

These hold for `check`, `spec`, `probe`, `smoke`, and `ab`.

- **Failure.** An sbt run failed if sbt exits with a non-zero code *or* logs a line starting
  with `[error]`.
- **Timeout.** A run which exceeds the limit is killed, with all its child processes, and the
  script prints `TIMEOUT` and exits with 124. Nothing is concluded from the cut-off output.
- **Output.** sbt is run in batch mode with colors and the progress display off. ANSI sequences
  which still arrive (munit paints its report regardless) are removed, and carriage returns become
  line breaks, before anything is read.

## The scripts

### check

`scripts/check [--clean] [--dump FILE]`

Compiles the main and the test source trees and prints one summary line - `OK` or `FAILED`, the
number of errors, the number of warnings - followed by a per-file table of the errors and one of
the warnings, most first. On a failed compile, the first compiler error appears before the tables:
its file, line and column, source excerpt, and message. The full `-explain` appendix stays in the
dump. If sbt failed without a recognized compiler error, its error lines are printed instead.

- `--clean` cleans first. An incremental compile re-reports nothing for files it does not
  recompile, so only a clean run gives the true warning count.
- `--dump FILE` also saves the full sbt output.
- Exit code: 0 for `OK`, 1 for `FAILED` or a bad option, 124 for a timeout.

### spec

`scripts/spec [--seq] [--dump FILE] (--all | <SuiteName>... [--test PATTERN])`

Use `--all` to run `sbt test`, or give suite names or patterns such as
`'io.github.makingthematrix.signals3.actors.*'` for `sbt testOnly`. The two modes are mutually
exclusive. Both print one result line per suite, each failing test with its report block, and the
totals. A report block is the assertion with its source excerpt, and for a comparison failure the
expected and the obtained value with their diff; the stack-trace frames are dropped. At most 30
blocks are printed - the rest are counted, and `--dump FILE` holds everything.

- `--test PATTERN` filters by **test name within the selected suites**, not by suite name. Give the
  name as written in `test("…")`, or use `*` as a wildcard. Quote names with spaces and patterns
  with wildcards so the shell passes one argument. For example:
  ```sh
  scripts/spec '*InitializableSpec' --test 'initialize runs the onInit behaviors exactly once'
  scripts/spec '*InitializableSpec' --test '*onInit behaviors*'
  ```
  All matching tests run. A filtered run that executes zero tests fails, even if no suite matched
  or all matches were ignored. Use `--seq` and `--dump` as usual; `--test` cannot accompany `--all`.
- `--dump FILE` writes the full normalized sbt output from the same run, without expanding the
  terminal report. It overwrites the file on success or failure; on timeout it saves what was captured.

- `--seq` runs the suites one after another instead of in parallel threads. The suites share the
  JVM-global `Behaviors` registry, so this takes cross-suite interference off the table when
  a failure is being debugged.
- If the tests did not get to run - they do not compile, or sbt failed earlier - the script prints
  sbt's errors and fails.
- munit's output-mode flags (such as `-o fail`) must not be passed through: they make every suite
  report 0 tests.
- Exit code: 0 on success (an **unfiltered** no-match still succeeds), 1 on failure, 124 on timeout.

### ab

`scripts/ab [--seq] [--test PATTERN] [--all] <git-ref> <SuiteName...>`

Runs the given suites twice - once on the current working tree, once on the git reference, checked
out in a throwaway worktree under the system temporary directory - and reports both verdicts, each
with the full `spec` report of its side. The way to prove a change without hand-swapping files:
`scripts/ab <ref-before-the-fix> <Suites>` should show the reference failing and the current tree
passing.

- The options mean what they mean for `spec`, on both sides. `--dump` is rejected: both reports are
  printed in full.
- The reference is verified (`git rev-parse`) before anything runs; the worktree is added with
  `--detach`, and removed after the run whatever the outcome. If the removal fails, the path is
  printed with the command to remove it by hand.
- The worktree build is cold - no `target/` is shared - so its side recompiles everything and takes
  longer.
- Exit code: 0 if both sides passed, 1 if a side failed or the usage was wrong, 124 if a side timed out.

### probe

`scripts/probe [-p <package>] [-f <file>]`

Answers "how does this snippet compile inside the library?" without touching the sources. It
writes the snippet - from the standard input, or from `-f <file>` - into a temporary file in the
main source tree, under the package given with `-p` (default: the root package of the library),
runs `sbt compile`, prints the diagnostics of the snippet and the compiler's summary, and removes
the file again, whatever the result.

- The snippet is a block of top-level definitions in the braces syntax, without a package clause.
- A successful probe ends with `[probe] compiled cleanly`.
- Exit code: 0 if it compiled (warnings allowed), 1 otherwise, 124 for a timeout.

### doc-refs

`scripts/doc-refs [--loose] [<FILE.md>...]`

Checks the `File.scala:NNN` references in the markdown files of the repository against the sources.
Run it after a code edit which touches files a doc points into, and before committing a doc: it
turns the manual line-by-line drift review into one command. No sbt is run.

- Every reference must hold: the file exists under `src/main/scala`, `src/test/scala`, or
  `scripts/src` (by name, wherever in the tree); the line exists in it; and unless `--loose` is
  given, one of the identifiers named on the doc line (in its backticked spans) appears on the
  referenced line or next to it - a reference usually points into the middle of a statement, and a
  doc line without identifiers, or one which names only the file, makes no claim about the content.
- A stale reference is reported with the content of the line it points at.
- Without file arguments every `.md` file of the repository is checked (the hidden directories and
  `target/` are skipped); with arguments only the named files are. What a fenced code block
  holds is not checked - an example is not a live reference.
- Exit code: 0 if every reference is valid, 1 if one is stale or the usage was wrong.

### mk-smoke

`scripts/mk-smoke <Name> [main|actors|priv|stress]`

Creates `<Name>.scala` in the main source tree: a temporary main object with a small harness
(`check(name)(condition)` prints `PASS`/`FAIL`, the main ends with `SMOKE OK` or `SMOKE FAILED`)
and a `TODO` where the checks go. A smoke is the way to verify a change when the test suite can't
run, e.g. in the middle of a refactoring.

- The flavor chooses the package and the skeleton: `main` (the default) and `stress` go to the
  root package, `actors` and `priv` to those packages. `stress` is a skeleton of mutating and
  reading threads for concurrency checks.
- It refuses to overwrite an existing file.
- Exit code: 0 if the file was created, 1 otherwise.

### smoke

`scripts/smoke [-k] [-v] <Name>`

Finds `<Name>.scala` under `src/main/scala`, runs its object with `sbt runMain`, prints the
`PASS`/`FAIL`/`SMOKE` lines and any error lines, and then deletes the file - but only if the main
actually ran. After a compile failure the file stays, so a typo does not cost the smoke.

- `-k` keeps the file in every case.
- `-v` prints the full sbt output - the way to see what the library itself printed.
- Exit code: 0 only if the smoke ran, printed `SMOKE OK`, and sbt succeeded; 1 otherwise; 124 for
  a timeout (the file is kept).

### git-guard

`scripts/git-guard [--i-know] <git args...>`

A gate in front of the git commands which can discard uncommitted work or act on a stash left by
someone else. For those it prints the stash list and the number of dirty files, and refuses to
run. Every other command goes straight to git, and git's exit code comes back.

- Refused: `stash pop|apply|clear|drop`; `reset --hard`; `clean` with the force flag in any form
  (`-f`, `-df`, `--force`); `checkout` and `restore` with `--`.
- `--i-know`, as the first argument, runs the command anyway.
- Exit code: 2 for a refusal, 1 for no arguments, otherwise git's.

### self-test

`scripts/self-test [--fast] [case...]`

The test suite of the other scripts. Run it after any change in `scripts/`.

| Kind | What a case does | Cases | Time |
|---|---|---|---|
| internal | Calls the functions the scripts are built from, in-process | 18 | milliseconds |
| contract | Runs a script as a command in a throwaway sandbox, with a fake sbt which replays an output captured from the real one | 81 | about 30 s together |
| e2e | Runs a script with the real sbt in the repository | 13 | about a minute |

(The counts are as of this writing; the times were measured on one machine.)

- `--fast` leaves the e2e cases out; `--e2e` runs only them; `--list` prints the case names.
  Cases can be named: `scripts/self-test check-ok e2e-probe-neg`.
- The e2e cases create and delete files under `src/`, so they are refused when `src/` has
  uncommitted changes. `--force` overrides that.
- The captured sbt outputs are in `scripts/fixtures`. When sbt or the compiler changes what it
  prints, a fixture is captured again from a real run, never edited by hand.
- A new behavior of a script gets a contract case.
- Exit code: 0 if every case passed, 1 if one failed or was unknown, 2 for a refusal or
  a bad option.

## Decisions

- **Scala, not shell.** The earlier bash versions judged an sbt run with `printf "$OUT" | grep -q`
  under `set -o pipefail`. With an output larger than a pipe buffer `grep` exits at its first
  match, `printf` dies on the closed pipe, and the pipeline counts as "no match" - a failed
  compile was reported as `OK`. A verdict is now computed from a string in memory.
- **Launchers, not Scala CLI shebang scripts.** With Scala 3.9.0 the wrapper which Scala CLI 1.10.1
  generates around a script prints compiler warnings on every run; plain main objects do not.
- **Exit code and error lines, both.** The log alone let failures through (see the first point);
  the exit code alone would if sbt were wrapped by something which loses it.
- **A timeout is an outcome of its own.** The bash versions read whatever a killed sbt had printed
  so far, found no error in it, and reported success.
- **Diagnostics are counted from their header lines**, not from the compiler's summary, which
  spells small numbers out ("three errors found"). A header without an `[Exxx]` code counts too:
  feature warnings have none.
- **A smoke "ran" if sbt announced it** (`running ...`) and the JVM found the main class. Harness
  text anywhere in the output is not proof: a compile error on a harness line quotes that line.
- **git-guard reads the arguments one by one**, as git receives them. Matching the whole command
  line as a string missed `clean -df` and `checkout -- <file>`.
- **The tests replay captured sbt output.** The large-output failure and the `--i-know` path of
  git-guard can't be exercised quickly or safely with the real sbt and the real repository. The
  e2e cases exist to show that the captures still match what sbt prints.

## Known limits

- The doc-refs symbol check is a heuristic: a reference which drifted onto a neighboring line can
  pass as valid if a named identifier sits near it, and the line-existence check alone says nothing
  about whether the reference still means what the doc says. It catches the common case - a code
  edit shifting or replacing what a doc points at - it does not prove the doc.
- git-guard covers only the forms listed above. `git restore <file>` and `git checkout <file>`
  without `--` discard changes too, and pass.
- The error and warning counts depend on the header format of the Scala 3 compiler as sbt prints
  it. If that format changes, the counts drop to zero; the `OK`/`FAILED` verdict does not depend
  on them.
- If two files under `src/main/scala` are called `<Name>.scala`, `smoke` takes the first by path.
