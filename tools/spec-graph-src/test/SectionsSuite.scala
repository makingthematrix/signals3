package tools.core

/**
 * The tests of the section splitter. The end-to-end suite covers the CLI; these pin the section
 * boundaries and line numbers the search hits report, and that fenced code hides its headings.
 */
class SectionsSuite extends munit.FunSuite {

  test("sections follow the heading trail with 1-based lines") {
    val content =
      """---
        |id: x
        |type: module-design
        |---
        |# Title
        |## Section A
        |body line
        |## Section B
        |""".stripMargin
    val sections = Sections.splitSections(content)
    assertEquals(sections.map(_.headings), List(List("Section A"), List("Section B")))
    assertEquals(sections.map(_.line), List(6, 8))
    assertEquals(sections.map(_.bodyLine), List(7, 9))
    assertEquals(sections.head.body, List("body line"))
  }

  test("a fenced code block hides its headings") {
    val content =
      """# Real
        |```scala
        |# Not a heading
        |```
        |## After
        |""".stripMargin
    val sections = Sections.splitSections(content)
    assertEquals(sections.map(_.headings), List(Nil, List("After")))
    assertEquals(sections.map(_.line), List(1, 5))
    assert(!sections.flatMap(_.headings).contains("Not a heading"))
  }

  test("cleanInline strips the inline markdown") {
    assertEquals(Sections.cleanInline("See [[Wiki Link]] and [text](http://x) with `code` and **bold**"), "See Wiki Link and text with code and bold")
  }
}
