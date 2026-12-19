package tools.core

import scala.collection.mutable
import scala.util.matching.Regex

/** A section of a spec file: its heading trail, its line span, and its body lines. */
final case class SpecSection(
    headings: List[String],
    line: Int,
    endLine: Int,
    body: List[String],
    bodyLine: Int
)

/**
 * The section splitter - a port of `tools/core/sections.ts` of makingthematrix.github.io.
 *
 * It scans the markdown block structure the way CommonMark does enough of it for specs: ATX and
 * setext headings inside block quotes and list items, fenced code blocks, and HTML blocks are
 * tracked so a `#` inside a fence or an HTML block is not a heading. Line numbers are 1-based,
 * as the original's are.
 */
object Sections {

  private val Fence = new Regex("^ {0,3}(`{3,}|~{3,})")
  private val ListMarker = new Regex("^ {0,3}(?:[-+*]|(\\d{1,9})[.)])(?= |$)")
  private val AtxHeading = new Regex("^ {0,3}(#{1,6})(?:[ \\t]+(.*?))?(?:[ \\t]+#+)?[ \\t]*$")
  private val ThematicBreak = new Regex("^ {0,3}(?:(?:-[ \\t]*){3,}|(?:\\*[ \\t]*){3,}|(?:_[ \\t]*){3,})$")
  private val SetextUnderline = new Regex("^ {0,3}(?:=+|-+)[ \\t]*$")
  private val BlockQuote = new Regex("^ {0,3}> ?")
  private val TabStop = 4

  private val HtmlBlockNames =
    "address|article|aside|base|basefont|blockquote|body|caption|center|col|colgroup|dd|details|dialog|dir|div|dl|dt|fieldset|figcaption|figure|footer|form|frame|frameset|h[1-6]|head|header|hr|html|iframe|legend|li|link|main|menu|menuitem|nav|noframes|ol|optgroup|option|p|param|search|section|summary|table|tbody|td|tfoot|th|thead|title|tr|track|ul"

  private val HtmlStarts: List[(Regex, Option[Regex])] = List(
    (
      new Regex("(?i)^<(?:pre|script|style|textarea)(?=[ \\t>]|$)"),
      Some(new Regex("(?i)</(?:pre|script|style|textarea)>"))
    ),
    (new Regex("^<!--"), Some(new Regex("-->"))),
    (new Regex("^<\\?"), Some(new Regex("\\?>"))),
    (new Regex("^<![A-Za-z]"), Some(new Regex(">"))),
    (new Regex("^<!\\[CDATA\\["), Some(new Regex("\\]\\]>"))),
    (new Regex(s"(?i)^</?(?:$HtmlBlockNames)(?=[ \\t>]|/>|$$)"), None)
  )

  private val HtmlAttribute =
    "[ \\t]+[A-Za-z_:][A-Za-z0-9_.:-]*(?:[ \\t]*=[ \\t]*(?:[^ \\t\"'=<>`/]+|'[^']*'|\"[^\"]*\"))?"

  private val HtmlCompleteTag = new Regex(
    s"^(?:<[A-Za-z][A-Za-z0-9-]*(?:$HtmlAttribute)*[ \\t]*/?>|</[A-Za-z][A-Za-z0-9-]*[ \\t]*>)[ \\t]*$$"
  )

  private val WikiLink = new Regex("\\[\\[([^\\]]+)\\]\\]")
  private val MdLink = new Regex("!?\\[([^\\]]*)\\]\\([^)]*\\)")
  private val Ticks = new Regex("`+")
  private val Bold = new Regex("\\*\\*|__")
  private val Spaces = new Regex(s"${Tokenize.JsSpaceClass}+")

  /** Strips the inline markdown of a heading or a snippet line, as the original does. */
  def cleanInline(text: String): String = {
    val step1 = WikiLink.replaceAllIn(text, "$1")
    val step2 = MdLink.replaceAllIn(step1, "$1")
    val step3 = Ticks.replaceAllIn(step2, "")
    val step4 = Bold.replaceAllIn(step3, "")
    val step5 = Spaces.replaceAllIn(step4, " ")
    Tokenize.jsTrim(step5)
  }

  private final case class Heading(index: Int, level: Int, text: String)

  private sealed trait Container
  private case object Quote extends Container
  private final class ListItem(val indent: Int, var opensBlank: Boolean, var blankSince: Boolean) extends Container

  private sealed trait HtmlBlock
  private case object HtmlClosed extends HtmlBlock
  private case object HtmlBlank extends HtmlBlock
  private final case class HtmlUntil(end: Regex) extends HtmlBlock

  private def closesFence(line: String, open: String): Boolean = {
    Fence.findFirstMatchIn(line) match {
      case None => false
      case Some(m) =>
        val marker = m.group(1)
        marker != null &&
        marker.charAt(0) == open.charAt(0) &&
        marker.length >= open.length &&
        Tokenize.jsTrim(line.substring(m.end)).isEmpty
    }
  }

  private def fenceMarker(text: String): Option[String] = {
    Fence.findFirstMatchIn(text) match {
      case None => None
      case Some(m) =>
        val marker = m.group(1)
        if (marker == null) None
        else if (marker.charAt(0) == '`' && text.substring(m.end).contains('`')) None
        else Some(marker)
    }
  }

  private def indentOf(line: String): Int = {
    val content = line.indexWhere(_ != ' ')
    if (content == -1) line.length else content
  }

  private def expandTabs(line: String): String = {
    if (!line.contains('\t')) line
    else {
      val expanded = new StringBuilder
      var i = 0
      while (i < line.length) {
        val char = line.charAt(i)
        if (char == '\t') expanded.append(" " * (TabStop - expanded.length % TabStop))
        else expanded.append(char)
        i += 1
      }
      expanded.toString
    }
  }

  private def htmlStart(text: String, inParagraph: Boolean): Option[HtmlBlock] = {
    val indent = indentOf(text)
    if (indent > 3 || indent >= text.length || text.charAt(indent) != '<') None
    else {
      val tag = text.substring(indent)
      HtmlStarts.find { case (start, _) => start.findFirstIn(tag).isDefined } match {
        case Some((_, end)) =>
          end match {
            case Some(re) =>
              if (re.findFirstIn(tag).isDefined) Some(HtmlClosed) else Some(HtmlUntil(re))
            case None => Some(HtmlBlank)
          }
        case None =>
          if (!inParagraph && HtmlCompleteTag.findFirstIn(tag).isDefined) Some(HtmlBlank) else None
      }
    }
  }

  private def listItemWidth(text: String, inParagraph: Boolean): Int = {
    ListMarker.findFirstMatchIn(text) match {
      case None => 0
      case Some(m) =>
        val after = text.substring(m.end)
        val empty = Tokenize.jsTrim(after).isEmpty
        val digits = m.group(1)
        if (inParagraph && (empty || (digits != null && digits != "1"))) 0
        else {
          val spaces = indentOf(after)
          m.end + (if (empty || spaces > TabStop) 1 else spaces)
        }
    }
  }

  private def interruptsParagraph(text: String): Boolean = {
    fenceMarker(text).isDefined ||
    htmlStart(text, inParagraph = true).isDefined ||
    AtxHeading.findFirstIn(text).isDefined ||
    ThematicBreak.findFirstIn(text).isDefined ||
    BlockQuote.findFirstIn(text).isDefined ||
    listItemWidth(text, inParagraph = false) > 0
  }

  /** Matches the line against the open containers; returns how many held and the remaining text. */
  private def continued(line: String, containers: List[Container]): (Int, String) = {
    var rest = line
    var matched = 0
    var i = 0
    var holding = true
    while (holding && i < containers.length) {
      containers(i) match {
        case Quote =>
          BlockQuote.findFirstMatchIn(rest) match {
            case None => holding = false
            case Some(q) =>
              rest = rest.substring(q.end)
              matched += 1
          }
        case item: ListItem =>
          if (Tokenize.jsTrim(rest).isEmpty) {
            if (item.opensBlank) item.blankSince = true
            rest = ""
            matched += 1
          } else {
            val held = !item.blankSince && indentOf(rest) >= item.indent
            item.opensBlank = false
            item.blankSince = false
            if (!held) holding = false
            else {
              rest = rest.substring(item.indent)
              matched += 1
            }
          }
      }
      i += 1
    }
    (matched, rest)
  }

  /** The headings of the body lines, with their line indices and levels. */
  private def headingsOf(lines: List[String], from: Int): List[Heading] = {
    val headings = mutable.ListBuffer[Heading]()
    val containers = mutable.ListBuffer[Container]()
    var fence: Option[String] = None
    var html: Option[HtmlBlock] = None
    var paragraph = false
    var code = false

    def truncate(matched: Int): Unit = {
      while (containers.length > matched) containers.remove(containers.length - 1)
    }

    def processLine(index: Int): Unit = {
      val (matched, rest0) = continued(expandTabs(lines(index)), containers.toList)
      var rest = rest0
      val blank = Tokenize.jsTrim(rest).isEmpty
      val inside = matched == containers.length
      fence match {
        case Some(open) =>
          if (inside) {
            if (closesFence(rest, open)) fence = None
            return
          }
          fence = None
        case None => ()
      }
      html match {
        case Some(block) =>
          if (inside && !(blank && block == HtmlBlank)) {
            block match {
              case HtmlUntil(re) => if (re.findFirstIn(rest).isDefined) html = None
              case _             => ()
            }
            return
          }
          html = None
        case None => ()
      }
      if (blank) {
        truncate(matched)
        paragraph = false
        if (!inside) code = false
        return
      }
      if (!inside) {
        if (paragraph && !interruptsParagraph(rest)) {
          if (htmlStart(rest, inParagraph = false).isDefined) {
            html = Some(HtmlBlank)
            paragraph = false
          }
          return
        }
        truncate(matched)
        paragraph = false
        code = false
      }
      var interrupting = paragraph || code
      var inParagraph = paragraph
      paragraph = false
      code = false
      var consuming = true
      while (consuming && ThematicBreak.findFirstIn(rest).isEmpty) {
        val quote = BlockQuote.findFirstMatchIn(rest)
        val width = quote match {
          case Some(q) => q.end
          case None    => listItemWidth(rest, interrupting)
        }
        if (width == 0) consuming = false
        else {
          rest = rest.substring(width)
          quote match {
            case Some(_) => containers += Quote
            case None    => containers += new ListItem(width, Tokenize.jsTrim(rest).isEmpty, blankSince = false)
          }
          interrupting = false
          inParagraph = false
        }
      }
      if (Tokenize.jsTrim(rest).isEmpty || ThematicBreak.findFirstIn(rest).isDefined) return
      if (!inParagraph && indentOf(rest) >= TabStop) {
        code = inside || containers.length > matched
        return
      }
      fence = fenceMarker(rest)
      if (fence.isDefined) return
      val block = htmlStart(rest, inParagraph)
      if (block.isDefined) {
        block match {
          case Some(HtmlClosed) => ()
          case Some(other)      => html = Some(other)
          case None             => ()
        }
        return
      }
      AtxHeading.findFirstMatchIn(rest) match {
        case Some(h) =>
          headings += Heading(
            index,
            Option(h.group(1)).map(_.length).getOrElse(1),
            cleanInline(Option(h.group(2)).getOrElse(""))
          )
          return
        case None => ()
      }
      paragraph = !(inParagraph && SetextUnderline.findFirstIn(rest).isDefined)
    }

    var index = from
    while (index < lines.length) {
      processLine(index)
      index += 1
    }
    headings.toList
  }

  /**
   * Splits a spec file into sections: the preamble, then one section per heading with its heading
   * trail. A single H1 title keeps its own section out of the trails. Fenced code and HTML blocks
   * hide their content from the heading scan.
   */
  def splitSections(content: String): List[SpecSection] = {
    val normalized = if (content.startsWith("\uFEFF")) content.substring(1) else content
    val lines = normalized.split("\n", -1).toList.map { line =>
      if (line.endsWith("\r")) line.dropRight(1) else line
    }
    val from = lines.length - Parse.parseFile(content).body.split("\n", -1).length
    val headings = headingsOf(lines, from)
    val titled =
      headings.headOption.exists(_.level == 1) && headings.count(_.level == 1) == 1
    val sections = mutable.ListBuffer[SpecSection]()

    def push(trail: List[String], start: Int, bodyStart: Int, end: Int): Unit = {
      val body = lines.slice(bodyStart, end)
      if (trail.nonEmpty || !body.forall(line => Tokenize.jsTrim(line).isEmpty)) {
        sections += SpecSection(trail, start + 1, end, body, bodyStart + 1)
      }
    }

    push(Nil, from, from, headings.headOption.map(_.index).getOrElse(lines.length))
    val trail = mutable.ListBuffer[Heading]()
    for ((heading, at) <- headings.zipWithIndex) {
      val end = headings.lift(at + 1).map(_.index).getOrElse(lines.length)
      if (titled && at == 0) {
        push(Nil, heading.index, heading.index + 1, end)
      } else {
        while (trail.lastOption.map(_.level).getOrElse(0) >= heading.level) {
          trail.remove(trail.length - 1)
        }
        trail += heading
        push(trail.iterator.map(_.text).toList, heading.index, heading.index + 1, end)
      }
    }
    sections.toList
  }
}
