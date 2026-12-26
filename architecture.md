---
id: signals3-architecture
type: architecture-design
status: active
title: Architecture
---

# Architecture

How the signals3 repository is built and how to work in it. The workflow rules for an agent
(which tests to run, which traps to avoid) live in `AGENTS.md`; the full specification of every
tool - every option, exit code, and the reasoning behind them - lives in `tools/SPEC.md`.
This file is the map: what is where, and how the everyday loop around the tools looks.

## The library

- `src/main/scala/io/github/makingthematrix/signals3/` - the core of the event streaming library:
  streams (`Stream`, `SourceStream`), signals (`Signal`, `SourceSignal`, and their combinators),
  generators, closeable futures, threading and event contexts, and the pluggable `Logger`.
- `.../actors/` - the actor model built on top of the streams: `Actor`/`BaseActor`, `ActorSystem`,
  behaviors, persistence (`Persistence.scala`), and `LogActor` - the system-level sink for log
  messages. The logging pipeline is documented in `actors/LogActor.md`.
- `.../priv/` - the internal machinery (stream and signal subscriptions, the behavior registry).
- `.../ui/` - dispatching to a UI thread (Android, JavaFX).
- `src/test/scala/...` - the munit suites. They run in parallel threads of one JVM and share the
  global `Behaviors` registry - see `AGENTS.md` for what that means in practice.

The feature documents, for a deeper read than this map:

| Document | Subject |
|---|---|
| `actors/LogActor.md` | The logging pipeline: the `log*` API, routing, fallbacks, timestamps |
| `actors/Persistence.md` | Actor persistence: planned shutdown/restart with full state recovery |
| `DifferentMessageTypes.md` | Actors with mixed message types, `ClassTag` matching, hierarchies |
| `BehaviorsRegistry.md` | The `Behaviors` registry and its ids |
| `BehaviorsRefactoring.md` | The refactor from in-actor functions to registered behaviors |
| `Issues.md` | Known problems and open questions |
| `TODO.md` | The roadmap |
| `resources/ActorSystem_HowTo.md` | A longer introduction to the actor system |

## The tools

`tools/` is the single home of the repository's development tooling; the files directly in it are
launchers. The build-loop helpers in `tools/src` wrap `sbt` and `git` and print verdicts which can be
trusted - so nobody has to read raw sbt output to know whether a step passed. The spec-graph CLI in
`tools/spec-graph-src` queries and maintains the repository's spec graph. Both are Scala CLI projects,
not part of the sbt build. The helpers run from anywhere; `tools/spec-graph` uses the current directory
as its spec root unless `--root DIR` says otherwise.

The everyday loop:

1. **Compile** - `tools/check --clean` (the `--clean` matters: only a clean compile reports
   every warning).
2. **Scope the tests** - `tools/test-scope`: maps the changed files to the suites which cover
   them, and prints the `tools/testsuite` command to run. *New* - see below.
3. **Test** - `tools/testsuite '<Suite>' ...` for the suites related to the change; `--all` for the
   whole suite; `--test '*pattern*'` to isolate a single test.
4. **Prove the change** - `tools/ab <git-ref> '<Suites>'`: the same suites on the current tree
   and on a reference.
5. **Check the docs** - `tools/doc-refs`: the `File.scala:NNN` references in the markdown files
   still point at what they claim.
6. **If the build-loop tools changed** - `tools/self-test`, their regression suite.
7. **If spec-graph or the specs changed** - `scala-cli test tools/spec-graph-src` and
   `tools/spec-graph validate`.

### `tools/testsuite` - modified: failures now show their values

`tools/testsuite [--seq] [--dump FILE] (--all | <Suites...> [--test PATTERN])`

A failing `assertEquals` used to be reported with only the assertion location and two lines of
source context - the expected and the obtained value, which munit prints in its terminal report,
never made it into the summary. Now each failing test is reported with its whole block: the
location, the source excerpt, the failure message, and the expected/obtained values with their
diff (`=> Diff (- expected, + obtained)`); the stack-trace frames are dropped. At most 30 failing
tests are printed - the rest are counted, and `--dump FILE` holds the full output.

How to use it when a test fails: read the diff first, then the location - the diff usually makes
the fix obvious without scrolling anywhere. The old way - rerunning with filters and guessing
what the test actually got - is gone.

### `tools/ab` - new: prove a change against a reference

`tools/ab [--seq] [--test PATTERN] [--all] <git-ref> <SuiteName...>`

Runs the given suites twice: once on the current working tree, once on the git reference
(a commit, `HEAD~1`, a branch), checked out in a throwaway worktree under the system temporary
directory. Both sides get the full `testsuite` report, plus one verdict line:

```
=== the current working tree ===
<the testsuite report of the current tree>
=== HEAD~1 (in a throwaway worktree) ===
<the testsuite report of the reference>
ab: the current tree PASSED, HEAD~1 FAILED
```

Use it whenever a change is supposed to fix a failure: run the failing suite on the code from
before the fix, and the proof is `ab` showing the reference failing and the current tree passing.
This replaces the manual way of doing it - stashing files, checking out the old version by hand,
restoring, hoping nothing was forgotten.

- The reference is verified before anything runs; a typo fails fast without running sbt.
- The worktree is removed after the run, whatever the outcome.
- Its sbt build is cold (no `target/` is shared), so the reference side recompiles everything and
  takes longer - budget a compile per run.
- Exit code: 0 if both sides passed, 1 if a side failed or the usage was wrong, 124 on a timeout.

### `tools/doc-refs` - new: verify the doc references

`tools/doc-refs [--loose] [<FILE.md>...]`

Checks every `File.scala:NNN` reference in the markdown files against the sources:

- the referenced file exists (by name, anywhere under `src/main/scala`, `src/test/scala`, or
  `tools/src`);
- the referenced line exists in it;
- unless `--loose` is given, one of the identifiers named next to the reference (in the doc
  line's backticked spans) appears on the referenced line or next to it - a reference usually
  points into the middle of a statement, and a doc line which names nothing but the file makes no
  claim about the content, only that the line exists.

A stale reference is reported with the content of the line it points at, so the fix is a look at
one line, not a hunt:

```
LogActor.md:49: ActorImpl.scala:281 - none of [ActorImpl.log, log] is on line 281 of
src/main/scala/.../ActorImpl.scala, or next to it; the line reads: ...
doc refs: FAILED | 1 of 22 refs are stale
```

Run it after a code edit which touches files a doc points into (its first run on this repository
caught five references shifted by a one-line edit), and before committing a doc. Without file
arguments it checks every `.md` file of the repository; with arguments, only the named ones.
The check is a detector, not a proof: it catches the common drift - a shift, a rename, a deleted
line - not every conceivable one.

### `tools/test-scope` - new: scope the test run to what changed

`tools/test-scope [--seq] [--all] [<file>...]`

Maps the changed files to the test suites which cover them, so a test run can be scoped to what
the change can break instead of running the full suite. Without file arguments it asks git for
the changed files; with arguments it uses those. It prints the `tools/testsuite` command to run:

```
Changed files (2):
  src/main/scala/.../actors/Persistence.scala
  src/main/scala/.../actors/BaseActor.scala

Test scopes:
  io.github.makingthematrix.signals3.actors.*

Run:
  tools/testsuite 'io.github.makingthematrix.signals3.actors.*'
```

The mapping is name-based: a main source `Foo.scala` is covered by `FooSpec.scala` in the same
package when that spec exists, and by the whole package (`pkg.*`) when it does not. A package
pattern subsumes the individual specs of the same package - if any changed file in a package lacks
a direct spec, the package pattern covers them all. A changed test file runs its own spec; a
changed test helper (such as `Utils.scala`) falls back to its package pattern. A change outside
the source trees (`build.sbt`, `tools/`) cannot be scoped and the printed command becomes
`tools/testsuite --all`.

No sbt is run - the tool only advises. Exit code: 0 always, 1 for a bad option.

### `tools/spec-graph` - query and maintain the spec graph

`tools/spec-graph [--root DIR] <search|grep|get|graph|create|update|delete|validate> [...]`

The local counterpart of the session tools named by the spec-graph workflow. It reads the spec graph
from the current directory unless `--root DIR` overrides it; the write subcommands change spec files,
and `validate` checks ids, links, and parent cycles after structural edits. Its parameters, output
contract, provenance, and deliberate deviations from the TypeScript original are in `tools/SPEC.md`.

### The rest of the build-loop helpers

| Tool | What it does |
|---|---|
| `tools/check [--clean] [--dump FILE]` | Compile the main and the test trees; error and warning counts; the first compiler error in full |
| `tools/probe` | How a snippet compiles inside the library, without touching the sources |
| `tools/mk-smoke <Name>` / `tools/smoke <Name>` | Create and run a temporary main object - for when the test suite cannot run |
| `tools/git-guard` | A safety gate in front of the git commands which can discard work |
| `tools/session-tag <show\|check\|set> <FILE.md> [ID]` | Read, check, or write the vibe session hashtag at the top of a task document |
| `tools/self-test` | The regression suite of the build-loop helpers - run it after any change in `tools/` |

The environment variables (`SCRIPTS_SBT_TIMEOUT`, `SCRIPTS_REPO_ROOT`, `SCRIPTS_HOME`), the shared
rules of every sbt run, the known limits, and the spec-graph provenance and deviations are in
`tools/SPEC.md`.
