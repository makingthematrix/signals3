package tools.core

/**
 * The tests of the frontmatter reader. The end-to-end suite covers the CLI; these pin the
 * reading semantics the port chose at the node level: BOM and CRLF handling, invalid YAML,
 * duplicate keys, and scalars that YAML 1.1 would resolve to something else.
 */
class ParseSuite extends munit.FunSuite {

  private def frontmatter(content: String): Option[Frontmatter] = Parse.parseFile(content).frontmatter

  test("a file without a fence has no frontmatter and the whole content as body") {
    val parsed = Parse.parseFile("# Hello\n")
    assertEquals(parsed.frontmatter, None)
    assertEquals(parsed.body, "# Hello\n")
  }

  test("a fence without a closing fence is no frontmatter") {
    val content = "---\nid: x\n"
    val parsed = Parse.parseFile(content)
    assertEquals(parsed.frontmatter, None)
    assertEquals(parsed.body, content)
  }

  test("invalid YAML frontmatter means no frontmatter, and the body is the whole content") {
    val content = "---\nid: [unclosed\n---\nbody\n"
    val parsed = Parse.parseFile(content)
    assertEquals(parsed.frontmatter, None)
    assertEquals(parsed.body, content)
  }

  test("a leading BOM is stripped for the split") {
    val parsed = Parse.parseFile("\uFEFF---\nid: x\ntype: module-design\n---\nbody\n")
    assertEquals(Parse.scalar(parsed.frontmatter.get, Fields.Id), Some("x"))
    assertEquals(parsed.body, "body\n")
  }

  test("CRLF line endings are accepted") {
    val parsed = Parse.parseFile("---\r\nid: x\r\ntype: module-design\r\n---\r\nbody\r\n")
    assertEquals(Parse.scalar(parsed.frontmatter.get, Fields.Id), Some("x"))
    assertEquals(parsed.body, "body\r\n")
  }

  test("an empty frontmatter is an empty map, not no frontmatter") {
    assertEquals(frontmatter("---\n---\nbody\n"), Some(Map.empty))
  }

  test("duplicate keys are rejected, like the npm yaml reader rejects them") {
    assertEquals(frontmatter("---\nid: a\nid: b\ntype: t\n---\n"), None)
  }

  test("duplicate keys are rejected in nested mappings") {
    val content =
      """---
        |id: x
        |type: module-design
        |metadata:
        |  first: 1
        |  first: 2
        |---
        |""".stripMargin
    assertEquals(frontmatter(content), None)
  }

  test("duplicate keys are rejected in mappings inside sequences") {
    val content =
      """---
        |id: x
        |type: module-design
        |metadata:
        |  - name: a
        |    name: b
        |---
        |""".stripMargin
    assertEquals(frontmatter(content), None)
  }

  test("updates reject duplicate keys anywhere in the frontmatter") {
    val content =
      """---
        |id: x
        |type: module-design
        |metadata:
        |  first: 1
        |  first: 2
        |---
        |body
        |""".stripMargin
    val result = Parse.updateFrontmatterText(content, FrontmatterEdit(set = List(Fields.Status -> "stale")))
    assert(result.isLeft, result.toString)
  }

  test("recursive aliases do not loop duplicate validation") {
    val content =
      """---
        |id: x
        |type: module-design
        |metadata: &meta
        |  self: *meta
        |---
        |""".stripMargin
    val parsed = frontmatter(content)
    assertEquals(Parse.scalar(parsed.get, Fields.Id), Some("x"))
  }

  test("scalars read at the node level keep their raw text") {
    val fm = frontmatter(
      "---\nid: x\ntype: module-design\ntitle: yes\ncount: 123\nquoted: \"Foo: Bar\"\nnothing: null\n---\n"
    ).get
    assertEquals(Parse.scalar(fm, Fields.Title), Some("yes"))
    assertEquals(Parse.scalar(fm, "count"), Some("123"))
    assertEquals(Parse.scalar(fm, "quoted"), Some("Foo: Bar"))
    assertEquals(Parse.scalar(fm, "nothing"), None)
  }

  test("list fields read as lists, scalar fields as one-element lists") {
    val fm = frontmatter("---\nid: x\ntype: module-design\ntags: [a, b]\nparent: goal\nempty: \"\"\n---\n").get
    assertEquals(Parse.list(fm, Fields.Tags), List("a", "b"))
    assertEquals(Parse.list(fm, Fields.Parent), List("goal"))
    assertEquals(Parse.list(fm, "empty"), Nil)
    assertEquals(Parse.scalar(fm, "empty"), None)
  }

  test("a file is a spec when its frontmatter carries a non-empty id and type") {
    assert(!Parse.isSpec(None))
    assert(!Parse.isSpec(Some(Map.empty)))
    assert(!Parse.isSpec(frontmatter("---\nid: x\n---\n")))
    assert(Parse.isSpec(frontmatter("---\nid: x\ntype: module-design\n---\n")))
    assert(!Parse.isSpec(frontmatter("---\nid: \"\"\ntype: module-design\n---\n")))
  }
}
