package tools

import java.io.{ByteArrayOutputStream, PrintStream}
import java.nio.charset.StandardCharsets
import java.nio.file.{Files, LinkOption, Path}
import scala.jdk.CollectionConverters.*

/**
 * The end-to-end tests of `tools/spec-graph` - a port of the cases of `tools/spec.test.ts` of
 * makingthematrix.github.io that this phase implements. Like the original, they run the CLI
 * against disposable temporary fixtures and never touch this repository's real specs; unlike the
 * original, which spawns a process per run, they call the CLI in-process with captured streams.
 */
class SpecGraphCliSuite extends munit.FunSuite {

  // The fixtures of tools/spec.test.ts, byte for byte.
  private val Auth: String =
    """---
      |# keep me
      |id: auth
      |type: module-design
      |status: active
      |title: Authentication
      |parent: goal
      |depends-on: [session]
      |tags: [security]
      |---
      |## Responsibility
      |Authentication checks passwords carefully.
      |""".stripMargin

  private val Session: String =
    """---
      |id: session
      |type: module-design
      |status: draft
      |title: Session
      |parent: goal
      |---
      |## Boundary
      |Sessions expire after inactivity.
      |""".stripMargin

  private val Goal: String =
    """---
      |id: goal
      |type: goal-and-requirements
      |status: active
      |title: Goals
      |tags: [root]
      |---
      |# Goals
      |## Goal
      |The product serves its users.
      |""".stripMargin

  private val DoneTask: String =
    """---
      |id: old-task
      |type: task-spec
      |status: done
      |title: Old task
      |parent: goal
      |---
      |## Purpose
      |Carefully wrap up the old work.
      |""".stripMargin

  private final case class RunResult(status: Int, stdout: String, stderr: String)

  private def write(root: Path, rel: String, content: String): Unit = {
    val abs = root.resolve(rel)
    Files.createDirectories(abs.getParent)
    Files.writeString(abs, content, StandardCharsets.UTF_8)
    ()
  }

  private def specRoot(): Path = {
    val root = Files.createTempDirectory("spec-graph-test-")
    write(root, "goal/SPEC.md", Goal)
    write(root, "modules/auth/SPEC.md", Auth)
    write(root, "modules/session/SPEC.md", Session)
    write(root, "tasks/TASK-old.md", DoneTask)
    root
  }

  private def deleteRecursively(path: Path): Unit = {
    if (Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) {
      val stream = Files.newDirectoryStream(path)
      try stream.iterator().asScala.foreach(deleteRecursively)
      finally stream.close()
    }
    Files.deleteIfExists(path)
    ()
  }

  private def withSpecRoot(body: Path => Unit): Unit = {
    val root = specRoot()
    try body(root)
    finally deleteRecursively(root)
  }

  private def run(root: Path, args: String*): RunResult = {
    val out = new ByteArrayOutputStream()
    val err = new ByteArrayOutputStream()
    val env = new Env(
      root,
      new PrintStream(out, true, StandardCharsets.UTF_8),
      new PrintStream(err, true, StandardCharsets.UTF_8)
    )
    val status = SpecGraphCli.run(args.toList, env)
    RunResult(status, out.toString(StandardCharsets.UTF_8), err.toString(StandardCharsets.UTF_8))
  }

  test("get ignores specs with nested duplicate keys") {
    withSpecRoot { root =>
      write(
        root,
        "modules/bad/SPEC.md",
        """---
          |id: bad
          |type: module-design
          |title: Bad
          |metadata:
          |  first: 1
          |  first: 2
          |---
          |""".stripMargin
      )
      val result = run(root, "get", "bad")
      assertEquals(result.status, 1)
      assert(result.stderr.contains("""Error: No spec with id "bad"."""), result.stderr)
    }
  }

  test("get returns frontmatter-derived links and reverse edges") {
    withSpecRoot { root =>
      val result = run(root, "get", "auth")
      assertEquals(result.status, 0)
      assert(result.stdout.contains("auth [module-design] — Authentication"), result.stdout)
      assert(result.stdout.contains("path: modules/auth/SPEC.md"), result.stdout)
      assert(result.stdout.contains("parent -> goal (goal/SPEC.md)"), result.stdout)
      assert(result.stdout.contains("depends-on -> session (modules/session/SPEC.md)"), result.stdout)

      val reverse = run(root, "get", "session")
      assert(
        reverse.stdout.contains("referenced by:\n  depends-on -> auth (modules/auth/SPEC.md)"),
        reverse.stdout
      )

      val missing = run(root, "get", "no-such-id")
      assertEquals(missing.status, 1)
      assert(missing.stderr.contains("""Error: No spec with id "no-such-id"."""), missing.stderr)
    }
  }

  test("graph walks subtree, ancestors, and neighbors") {
    withSpecRoot { root =>
      val subtree = run(root, "graph", "goal", "--direction", "subtree", "--depth", "2")
      assert(subtree.stdout.contains("nodes (3):"), subtree.stdout)
      assert(subtree.stdout.contains("edges (2):"), subtree.stdout)

      val ancestors = run(root, "graph", "auth", "--direction", "ancestors")
      assert(ancestors.stdout.contains("auth --parent--> goal"), ancestors.stdout)

      val neighbors = run(root, "graph", "session", "--direction", "neighbors", "--edge", "depends-on")
      assert(neighbors.stdout.contains("auth --depends-on--> session"), neighbors.stdout)

      assertEquals(run(root, "graph", "goal", "--direction", "sideways").status, 1)
    }
  }

  test("graph reports missing targets") {
    withSpecRoot { root =>
      val result = run(root, "graph", "auth", "--direction", "neighbors", "--edge", "parent")
      assert(result.stdout.contains("auth --parent--> goal"), result.stdout)

      write(root, "modules/auth/SPEC.md", Auth.replace("parent: goal", "parent: ghost"))
      val dangling = run(root, "graph", "auth", "--direction", "ancestors")
      assert(dangling.stdout.contains("missing targets: ghost"), dangling.stdout)
    }
  }

  test("grep matches substrings case-insensitively by default") {
    withSpecRoot { root =>
      val result = run(root, "grep", "CAREFULLY")
      assertEquals(result.status, 0)
      assert(
        "modules/auth/SPEC\\.md:\\d+: Authentication checks passwords carefully\\.".r
          .findFirstIn(result.stdout).isDefined,
        result.stdout
      )
      assert(!result.stdout.contains("TASK-old"), result.stdout)
    }
  }

  test("grep honors --case-sensitive and --regex") {
    withSpecRoot { root =>
      assert(!run(root, "grep", "CAREFULLY", "--case-sensitive").stdout.contains("auth"))
      val regex = run(root, "grep", "pass(word)?", "--regex")
      assert(
        "modules/auth/SPEC\\.md:\\d+: Authentication checks passwords carefully\\.".r
          .findFirstIn(regex.stdout).isDefined,
        regex.stdout
      )
    }
  }

  test("grep filters by tag and admits retired task-specs only when filtered for them") {
    withSpecRoot { root =>
      val tagged = run(root, "grep", "carefully", "--tag", "security")
      assert(tagged.stdout.contains("modules/auth/SPEC.md"), tagged.stdout)

      val rootOnly = run(root, "grep", "carefully", "--tag", "root")
      assert(rootOnly.stdout.contains("No matches."), rootOnly.stdout)

      val tasks = run(root, "grep", "carefully", "--type", "task-spec")
      assert(tasks.stdout.contains("tasks/TASK-old.md"), tasks.stdout)
      assert(!tasks.stdout.contains("modules/auth"), tasks.stdout)

      val byDependsOn = run(root, "grep", "carefully", "--depends-on", "session")
      assert(byDependsOn.stdout.contains("modules/auth/SPEC.md"), byDependsOn.stdout)
    }
  }

  test("grep pages by offset and tells the caller where to continue") {
    withSpecRoot { root =>
      val first = run(root, "grep", "the", "--limit", "1")
      assert(first.stdout.contains("1 match(es)"), first.stdout)
      assert(first.stdout.contains("--offset 1"), first.stdout)

      val second = run(root, "grep", "the", "--limit", "1", "--offset", "1")
      assert(second.stdout.trim.nonEmpty)
      assertNotEquals(first.stdout, second.stdout)
    }
  }

  test("grep rejects an invalid regex") {
    withSpecRoot { root =>
      val result = run(root, "grep", "[", "--regex")
      assertEquals(result.status, 1)
      assert(result.stderr.contains("Error: Invalid search pattern:"), result.stderr)
    }
  }

  test("arguments after -- are positional") {
    withSpecRoot { root =>
      val dashed = run(root, "grep", "--", "--regex")
      assertEquals(dashed.status, 0)
      assert(dashed.stdout.contains("No matches."), dashed.stdout)

      val literal = run(root, "grep", "--", "carefully")
      assertEquals(literal.status, 0)
      assert(literal.stdout.contains("modules/auth/SPEC.md"), literal.stdout)

      val marker = run(root, "grep", "--", "--")
      assertEquals(marker.status, 0)
      assertEquals(run(root, "get", "--", "auth").status, 0)
    }
  }

  test("numeric options accept JavaScript number forms") {
    withSpecRoot { root =>
      assertEquals(run(root, "grep", "carefully", "--limit", "1.0").status, 0)
      assertEquals(run(root, "grep", "carefully", "--limit", "1e2").status, 0)
      assertEquals(run(root, "grep", "carefully", "--limit", "0x10").status, 0)
      assertEquals(run(root, "grep", "carefully", "--offset", "0b0").status, 0)
      assertEquals(run(root, "grep", "carefully", "--offset", "0o0").status, 0)
      assertEquals(run(root, "grep", "carefully", "--offset=").status, 0)
      assertEquals(run(root, "search", "authentication", "--limit", " 2 ").status, 0)

      val depth = run(root, "graph", "goal", "--direction", "subtree", "--depth", "1e2")
      assertEquals(depth.status, 0)
      assert(depth.stdout.contains("depth 100"), depth.stdout)
    }
  }

  test("numeric options reject non-numeric and fractional values") {
    withSpecRoot { root =>
      List("1.5", "NaN", "Infinity", "1_0", "-0x1").foreach { value =>
        val result = run(root, "grep", "carefully", "--limit", value)
        assertEquals(result.status, 1, value)
      }
      assertEquals(run(root, "grep", "carefully", "--offset", "-1").status, 1)
    }
  }

  test("large integral options do not overflow") {
    withSpecRoot { root =>
      val exponential = run(root, "graph", "goal", "--direction", "subtree", "--depth", "1e21")
      assertEquals(exponential.status, 0)
      assert(exponential.stdout.contains("depth 1e+21"), exponential.stdout)

      val plain = run(root, "graph", "goal", "--direction", "subtree", "--depth", "1e20")
      assertEquals(plain.status, 0)
      assert(plain.stdout.contains("depth 100000000000000000000"), plain.stdout)

      val maxSafeOffset = run(root, "grep", "carefully", "--offset", "9007199254740991")
      assertEquals(maxSafeOffset.status, 0)
      assert(maxSafeOffset.stdout.contains("No matches."), maxSafeOffset.stdout)

      val unsafeOffset = run(root, "grep", "carefully", "--offset", "9007199254740992")
      assertEquals(unsafeOffset.status, 1)
      assert(unsafeOffset.stderr.contains("Error: Invalid search pattern: Invalid match offset."), unsafeOffset.stderr)

      val offset = run(root, "grep", "carefully", "--offset", "1e21")
      assertEquals(offset.status, 1)
      assert(offset.stderr.contains("Error: Invalid search pattern: Invalid match offset."), offset.stderr)
      assertEquals(run(root, "grep", "carefully", "--limit", "1e21").status, 0)
    }
  }

  test("search ranks the section that answers the question") {
    withSpecRoot { root =>
      val result = run(root, "search", "how does authentication check passwords")
      assertEquals(result.status, 0)
      assert(
        "modules/auth/SPEC\\.md:\\d+ {2}Authentication › Responsibility".r
          .findFirstIn(result.stdout).isDefined,
        result.stdout
      )
      assert(result.stdout.contains("carefully"), result.stdout)

      val narrowed = run(root, "search", "how does authentication check passwords", "--type", "goal-and-requirements")
      assert(!narrowed.stdout.contains("modules/auth"), narrowed.stdout)
    }
  }

  test("search skips finished task-specs unless filtered for task-spec") {
    withSpecRoot { root =>
      assert(!run(root, "search", "old work").stdout.contains("TASK-old"))
      val tasks = run(root, "search", "old work", "--type", "task-spec")
      assert(tasks.stdout.contains("tasks/TASK-old.md"), tasks.stdout)
    }
  }

  test("search validates its arguments") {
    withSpecRoot { root =>
      val none = run(root, "search")
      assertEquals(none.status, 1)
      assert(none.stderr.contains("Error: spec search needs at least one query phrasing."), none.stderr)

      val blank = run(root, "search", "   ")
      assertEquals(blank.status, 1)
      assert(blank.stderr.contains("Error: spec search needs a non-empty query."), blank.stderr)

      assertEquals(run(root, "search", "x", "--limit", "0").status, 1)
    }
  }

  test("validate reports dangling links, duplicate ids, and parent cycles") {
    withSpecRoot { root =>
      assert(run(root, "validate").stdout.contains("Spec-graph is valid: no issues found."))

      write(root, "modules/auth/SPEC.md", Auth.replace("parent: goal", "parent: ghost"))
      val dangling = run(root, "validate")
      assert(dangling.stdout.contains("Dangling links (1):"), dangling.stdout)
      assert(
        dangling.stdout.contains("auth (modules/auth/SPEC.md) --parent--> ghost [missing]"),
        dangling.stdout
      )
    }

    withSpecRoot { root =>
      write(root, "mirror/SPEC.md", Auth)
      val result = run(root, "validate")
      assert(result.stdout.contains("Duplicate ids (1):"), result.stdout)
      assert(
        result.stdout.matches(
          "(?s).*auth: (mirror/SPEC\\.md, modules/auth/SPEC\\.md|modules/auth/SPEC\\.md, mirror/SPEC\\.md).*"
        ),
        result.stdout
      )
    }

    val cycle = Files.createTempDirectory("spec-graph-test-")
    try {
      write(cycle, "a/SPEC.md", "---\nid: a\ntype: module-design\ntitle: A\nparent: b\n---\n")
      write(cycle, "b/SPEC.md", "---\nid: b\ntype: module-design\ntitle: B\nparent: a\n---\n")
      assert(run(cycle, "validate").stdout.contains("Parent cycles (1):"))
    } finally deleteRecursively(cycle)
  }

  test("usage prints help when called without a command") {
    withSpecRoot { root =>
      val help = run(root, "help")
      assertEquals(help.status, 0)
      assert(help.stdout.contains("Usage: tools/spec-graph"), help.stdout)

      val noCommand = run(root)
      assertEquals(noCommand.status, 0)
      assert(noCommand.stdout.contains("Usage: tools/spec-graph"), noCommand.stdout)

      assertEquals(run(root, "bogus").status, 1)
    }
  }

  test("--root overrides the environment root") {
    withSpecRoot { root =>
      val elsewhere = Files.createTempDirectory("spec-graph-empty-")
      try {
        val out = new ByteArrayOutputStream()
        val err = new ByteArrayOutputStream()
        val env = new Env(
          elsewhere,
          new PrintStream(out, true, StandardCharsets.UTF_8),
          new PrintStream(err, true, StandardCharsets.UTF_8)
        )
        val status = SpecGraphCli.run(List("--root", root.toString, "get", "auth"), env)
        assertEquals(status, 0)
        assert(out.toString(StandardCharsets.UTF_8).contains("auth [module-design] — Authentication"))

        // without --root, the empty root finds nothing
        assertEquals(run(elsewhere, "get", "auth").status, 1)
      } finally deleteRecursively(elsewhere)
    }
  }

  test("create scaffolds a new spec and refuses bad ones") {
    withSpecRoot { root =>
      val created = run(
        root, "create", "src/cache/SPEC.md",
        "--id", "cache", "--type", "module-design", "--title", "Cache",
        "--status", "draft", "--parent", "goal", "--tags", "perf, io"
      )
      assertEquals(created.status, 0)
      assert(created.stdout.contains("Created src/cache/SPEC.md (id: cache)."), created.stdout)
      val content = Files.readString(root.resolve("src/cache/SPEC.md"), StandardCharsets.UTF_8)
      assert(content.contains("id: cache"), content)
      assert(content.contains("tags: [perf, io]"), content)
      assert(content.contains("## Responsibility"), content)
      assert(content.contains("## Boundary"), content)
      assertEquals(run(root, "get", "cache").status, 0)

      val existing = run(root, "create", "src/cache/SPEC.md", "--id", "other", "--type", "module-design", "--title", "Other")
      assert(existing.stderr.contains("File already exists: src/cache/SPEC.md"), existing.stderr)

      val duplicate = run(root, "create", "src/other/SPEC.md", "--id", "auth", "--type", "module-design", "--title", "Other")
      assert(duplicate.stderr.contains("""Spec id "auth" is already in use."""), duplicate.stderr)

      val ignored = run(root, "create", "node_modules/x/SPEC.md", "--id", "nm", "--type", "module-design", "--title", "Nope")
      assert(ignored.stderr.contains("ignored directory"), ignored.stderr)

      val badType = run(root, "create", "src/bad/SPEC.md", "--id", "bad", "--type", "bogus", "--title", "Bad")
      assert(badType.stderr.contains("--type must be one of"), badType.stderr)
    }
  }

  test("update edits frontmatter only, preserving comments and prose") {
    withSpecRoot { root =>
      val updated = run(root, "update", "auth", "--set", "status=stale", "--add-list", "depends-on=cache")
      assertEquals(updated.status, 0)
      assert(updated.stdout.contains("Updated frontmatter of modules/auth/SPEC.md (id: auth)."), updated.stdout)
      val content = Files.readString(root.resolve("modules/auth/SPEC.md"), StandardCharsets.UTF_8)
      assert(content.contains("# keep me"), content)
      assert(content.contains("status: stale"), content)
      assert(content.contains("depends-on: [session, cache]"), content)
      assert(content.contains("Authentication checks passwords carefully."), content)
      assert(run(root, "get", "auth").stdout.contains("depends-on -> cache (missing)"))

      val rename = run(root, "update", "auth", "--set", "id=new-auth")
      assert(rename.stderr.contains("Cannot rename a spec's id via set."), rename.stderr)

      val listSet = run(root, "update", "auth", "--set", "depends-on=x")
      assert(listSet.stderr.contains("Use addList/removeList to edit the list field"), listSet.stderr)

      val unknownField = run(root, "update", "auth", "--add-list", "bogus=x")
      assert(unknownField.stderr.contains("""Unknown list field "bogus""""), unknownField.stderr)

      val removed = run(root, "update", "auth", "--remove-list", "depends-on=cache")
      assertEquals(removed.status, 0)
      val afterRemove = Files.readString(root.resolve("modules/auth/SPEC.md"), StandardCharsets.UTF_8)
      assert(afterRemove.contains("depends-on: [session]"), afterRemove)
    }
  }

  test("delete removes the spec file by id") {
    withSpecRoot { root =>
      val removed = run(root, "delete", "session")
      assertEquals(removed.status, 0)
      assert(removed.stdout.contains("Deleted modules/session/SPEC.md (id: session)."), removed.stdout)
      assertEquals(run(root, "get", "session").status, 1)
      assertEquals(run(root, "delete", "session").status, 1)
    }
  }
}
