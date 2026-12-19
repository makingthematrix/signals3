package tools.core

import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.regex.Pattern
import scala.collection.mutable

/** A spec file with its full content, as the grep and the search see it. */
final case class SpecContentEntry(path: String, content: String, frontmatter: Frontmatter)

/** One grep match: the file, the 1-based line, and the trimmed line as the snippet. */
final case class GrepMatch(path: String, line: Int, snippet: String)

/** The result of a grep: the matches, whether they were cut short, and where to continue. */
final case class GrepResult(matches: List[GrepMatch], truncated: Boolean, nextOffset: Option[Long])

/**
 * The queries over the graph - a port of `tools/core/query.ts` of makingthematrix.github.io.
 * This phase ports the metadata filters and the graph slices; the grep lives in the next phase.
 */
object Query {

  val TaskSpecType = "task-spec"
  val SliceDirections: List[String] = List("subtree", "ancestors", "neighbors")

  /** A finished task-spec: type task-spec with status done. Search and slices skip it. */
  def isRetiredTaskSpec(fm: Frontmatter): Boolean =
    Parse.scalar(fm, Fields.Type).contains(TaskSpecType) && Parse.scalar(fm, Fields.Status).contains("done")

  /** The metadata filters of the search and grep commands. */
  final case class SpecFilters(
      specType: Option[String] = None,
      tag: Option[String] = None,
      parent: Option[String] = None,
      dependsOn: Option[String] = None
  )

  /**
   * Whether a frontmatter passes the filters. A retired task-spec is skipped unless the filters
   * ask for task-specs explicitly.
   */
  def matchesFilters(fm: Frontmatter, filters: SpecFilters): Boolean = {
    if (!filters.specType.contains(TaskSpecType) && isRetiredTaskSpec(fm)) false
    else if (filters.specType.isDefined && Parse.scalar(fm, Fields.Type) != filters.specType) false
    else if (filters.parent.isDefined && Parse.scalar(fm, Fields.Parent) != filters.parent) false
    else if (filters.tag.isDefined && !Parse.list(fm, Fields.Tags).contains(filters.tag.get)) false
    else if (filters.dependsOn.isDefined && !Parse.list(fm, Fields.DependsOn).contains(filters.dependsOn.get)) false
    else true
  }

  /** The default limit of a grep, and the cap the CLI clamps to. */
  val DefaultGrepLimit = 200

  /** JavaScript's greatest safe integer, the original grep's greatest valid match offset. */
  private val MaxSafeInteger = 9007199254740991L

  /** The options of a grep. */
  final case class GrepOptions(
      pattern: String,
      regex: Boolean = false,
      ignoreCase: Boolean = true,
      limit: Option[Int] = None,
      offset: Long = 0,
      maxBytes: Long = Long.MaxValue,
      filters: SpecFilters = SpecFilters()
  )

  /** The line of a match as the CLI prints it. */
  def formatGrepMatch(m: GrepMatch): String = s"${m.path}:${m.line}: ${m.snippet}"

  /** The line matcher of a grep: a regex, or a substring, case-insensitive by default. */
  private def buildMatcher(opts: GrepOptions): String => Boolean = {
    if (opts.regex) {
      val flags = if (opts.ignoreCase) Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE else 0
      val pattern = Pattern.compile(opts.pattern, flags)
      line => pattern.matcher(line).find()
    } else if (opts.ignoreCase) {
      val needle = opts.pattern.toLowerCase(Locale.ROOT)
      line => line.toLowerCase(Locale.ROOT).contains(needle)
    } else {
      line => line.contains(opts.pattern)
    }
  }

  /**
   * Greps the content of the spec files that pass the filters. Matches are paged: `offset`
   * skips that many matches, and when the limit or the byte budget cuts the result short, the
   * result says so and names the offset to continue from. A line is matched without its line
   * ending, and the first line without a leading BOM.
   */
  def grepSpecs(entries: List[SpecContentEntry], opts: GrepOptions): GrepResult = {
    val requested = opts.limit.getOrElse(DefaultGrepLimit)
    val limit = if (requested > 0) requested else DefaultGrepLimit
    val offset = opts.offset
    if (offset < 0 || offset > MaxSafeInteger) throw new IllegalArgumentException("Invalid match offset.")
    val matcher = buildMatcher(opts)
    val matches = mutable.ListBuffer[GrepMatch]()
    var skipped = 0L
    var bytes = 0L
    var truncated = false
    var nextOffset: Option[Long] = None
    var done = false
    for (entry <- entries if !done && matchesFilters(entry.frontmatter, opts.filters)) {
      val lines = entry.content.split("\n", -1)
      var i = 0
      while (i < lines.length && !done) {
        val raw = lines(i)
        val withoutBom = if (i == 0 && raw.startsWith("\uFEFF")) raw.substring(1) else raw
        val line = if (withoutBom.endsWith("\r")) withoutBom.dropRight(1) else withoutBom
        if (matcher(line)) {
          if (skipped < offset) skipped += 1
          else {
            val m = GrepMatch(entry.path, i + 1, Tokenize.jsTrim(line))
            val size = formatGrepMatch(m).getBytes(StandardCharsets.UTF_8).length + 1
            if (matches.length >= limit || (matches.nonEmpty && bytes + size > opts.maxBytes)) {
              truncated = true
              nextOffset = Some(offset + matches.length.toLong)
              done = true
            } else {
              matches += m
              bytes += size
            }
          }
        }
        i += 1
      }
    }
    GrepResult(matches.toList, truncated, nextOffset)
  }

  /** The options of a graph slice. */
  final case class SliceOptions(root: String, depth: Option[Long], direction: String, edge: Option[String])

  /** A bounded slice of the graph around a root. */
  final case class GraphSlice(
      root: String,
      direction: String,
      nodes: List[SpecNode],
      edges: List[SpecEdge],
      missing: List[String]
  )

  /**
   * The slice of the graph around the root, walking `depth` steps in the given direction:
   * `subtree` follows parent links down, `ancestors` follows them up, `neighbors` follows the
   * given edge kind (depends-on by default) both ways. Retired task-specs are skipped, targets
   * without a node are reported as missing, and nodes and edges keep their discovery order.
   */
  def graphSlice(graph: SpecGraph, opts: SliceOptions): GraphSlice = {
    val depth = opts.depth.getOrElse(1L)
    val included = mutable.LinkedHashSet[String](opts.root)
    val edges = mutable.ListBuffer[SpecEdge]()
    val seenEdges = mutable.Set[String]()
    val missing = mutable.LinkedHashSet[String]()

    def retired(id: String): Boolean =
      id != opts.root && graph.nodes.get(id).exists(node => isRetiredTaskSpec(node.frontmatter))

    def walk(next: String => List[(String, SpecEdge)]): Unit = {
      var frontier = List(opts.root)
      var step = 0L
      var done = false
      while (step < depth && !done) {
        val nextFrontier = mutable.ListBuffer[String]()
        for (id <- frontier; (to, edge) <- next(id) if !retired(to)) {
          val key = s"${edge.from}\u0000${edge.kind}\u0000${edge.to}"
          if (!seenEdges.contains(key)) {
            seenEdges += key
            edges += edge
          }
          if (!graph.nodes.contains(to)) missing += to
          if (!included.contains(to)) {
            included += to
            nextFrontier += to
          }
        }
        if (nextFrontier.isEmpty) done = true
        else frontier = nextFrontier.toList
        step += 1
      }
    }

    opts.direction match {
      case "subtree" =>
        walk(id => graph.reverseTargets(Fields.Parent, id).map(child => (child, SpecEdge(child, id, Fields.Parent))))
      case "ancestors" =>
        walk(id => graph.forwardTargets(Fields.Parent, id).map(parent => (parent, SpecEdge(id, parent, Fields.Parent))))
      case _ =>
        val edge = opts.edge.getOrElse(Fields.DependsOn)
        walk { id =>
          val out = graph.forwardTargets(edge, id).map(to => (to, SpecEdge(id, to, edge)))
          val inc = graph.reverseTargets(edge, id).map(from => (from, SpecEdge(from, id, edge)))
          out ++ inc
        }
    }

    GraphSlice(
      root = opts.root,
      direction = opts.direction,
      nodes = included.iterator.toList.flatMap(graph.nodes.get),
      edges = edges.toList,
      missing = missing.iterator.toList
    )
  }
}
