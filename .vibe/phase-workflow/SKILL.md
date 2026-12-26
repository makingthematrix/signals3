---
name: phase-workflow
description: "Use when implementing a phase from a phased roadmap document (e.g. Persistence.md TODO list). Codifies the implement-test-review-document-compact cycle. Not for initial design (use brainstorming) or bug fixes outside a roadmap."
---

# Phase Workflow

## When to use

When the user says "implement phase N" or "continue with phase N" from a roadmap document that has
a phased TODO list (like `actors/Persistence.md`). This skill codifies the cycle that keeps quality
high and context fresh across a long multi-phase implementation.

## The cycle

For each phase on the roadmap:

1. **Compact first.** Run `/compact` before starting a new phase. The previous phase's details are
   in the task document and the git history; the context window is needed for the new work.

2. **Check session continuity.** Run `tools/session-tag check <TASK.md>` to verify the session
   hashtag matches. If it does not match, stop and notify the user immediately - do not proceed
   until they decide whether to update the stored tag.

3. **Read the phase.** Read the TODO item and any implementation notes in the task document.
   Understand what "done" looks like for this phase before writing code.

4. **Implement.** Write the code. Follow the project's coding standards (AGENTS.md): no exceptions
   in production code, Scala 3 braces syntax, short Scaladoc, reuse existing code.

5. **Compile clean.** Run `tools/check --clean`. The result must be `0 errors, 0 warnings`.
   Fix everything before moving on.

6. **Scope the tests.** Run `tools/test-scope` to map the changed files to the test suites that
   cover them. Run those suites with `tools/testsuite <scopes> --seq`.

   - If the work touches only `actors/`, the scope will be `io.github.makingthematrix.signals3.actors.*`.
   - If the work touches code outside `actors/` (e.g. `Initializable.scala`, `Pausable.scala`),
     the scope widens automatically.
   - Run the full suite (`tools/testsuite --all --seq`) only when the change affects code outside
     the actors package or before committing.

7. **Review.** Send the phase diff to the reviewer sub-agent. Re-use an existing idle reviewer
   via `send_message` rather than spawning a new one. Wait for the review, then address every
   finding before marking the phase done. The reviewer configuration is in `.vibe/agents/reviewer.toml`.

8. **Update the task document.** Mark the phase's checkboxes as DONE. Add implementation notes:
   what was built, deviations from the plan, known limitations, decisions made.

9. **Verify doc references.** Run `tools/doc-refs <TASK.md>` to confirm any `File.scala:NNN`
   references in the task document still point at the right lines.

10. **Report and stop.** Summarize what was done. Do not start the next phase without the user's
    go-ahead - they may want to review, adjust, or compact first.

## Red flags

- Skipping the compact before a phase - context pollution causes mistakes.
- Running the full test suite when a scoped run would do - it wastes minutes.
- Marking a phase DONE before the reviewer has weighed in.
- Starting the next phase without the user's explicit go-ahead.
- Ignoring a session-tag mismatch - the user must decide consciously.

## Session tag management

The task document's first line holds `<!-- vibe-session: <id> -->`. Manage it with:

- `tools/session-tag show <FILE.md>` - print the stored tag
- `tools/session-tag check <FILE.md>` - compare with the current session; exit 1 on mismatch
- `tools/session-tag set <FILE.md> [ID]` - update the stored tag (defaults to current session)
