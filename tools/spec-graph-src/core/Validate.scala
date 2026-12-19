package tools.core

import scala.collection.mutable

/** A link whose target has no spec node. */
final case class DanglingLink(from: String, fromPath: String, kind: String, target: String)

/** An id claimed by more than one spec file. */
final case class DuplicateId(id: String, paths: List[String])

/** A cycle of parent links. */
final case class ParentCycle(ids: List[String])

/** The result of validating a graph. */
final case class ValidationReport(
    danglingLinks: List[DanglingLink],
    duplicateIds: List[DuplicateId],
    parentCycles: List[ParentCycle]
)

/** The validation of the spec graph - a port of `tools/core/validate.ts` of makingthematrix.github.io. */
object Validate {

  /** Whether the report found nothing. */
  def isValid(report: ValidationReport): Boolean =
    report.danglingLinks.isEmpty && report.duplicateIds.isEmpty && report.parentCycles.isEmpty

  /**
   * The parent cycles of the graph. Each node is walked up its parent chain once; a chain that
   * meets itself yields the ring from the first occurrence, and rings are deduplicated by their
   * sorted members, as in the original.
   */
  private def findParentCycles(graph: SpecGraph): List[ParentCycle] = {
    val cycles = mutable.ListBuffer[ParentCycle]()
    val seen = mutable.Set[String]()
    for (startId <- graph.nodes.keys if !seen.contains(startId)) {
      val path = mutable.ListBuffer[String]()
      val onPath = mutable.Map[String, Int]()
      var current: Option[String] = Some(startId)
      var walking = true
      while (walking && current.isDefined && graph.nodes.contains(current.get)) {
        val id = current.get
        if (onPath.contains(id)) {
          val ring = path.drop(onPath(id)).toList
          val key = ring.sorted.mkString("\u0000")
          if (!cycles.exists(cycle => cycle.ids.sorted.mkString("\u0000") == key)) cycles += ParentCycle(ring)
          walking = false
        } else if (seen.contains(id)) walking = false
        else {
          onPath(id) = path.length
          path += id
          current = Parse.scalar(graph.nodes(id).frontmatter, Fields.Parent)
        }
      }
      path.foreach(seen += _)
    }
    cycles.toList
  }

  /**
   * Validates the graph: every link target must be a node, every id must be unique, and the
   * parent links must not cycle.
   */
  def validateGraph(graph: SpecGraph): ValidationReport = {
    val dangling = mutable.ListBuffer[DanglingLink]()
    for (node <- graph.nodes.values; kind <- Graph.LinkKinds; target <- Graph.linkTargets(node.frontmatter, kind)) {
      if (!graph.nodes.contains(target)) dangling += DanglingLink(node.id, node.path, kind, target)
    }
    val duplicates = graph.duplicateIds.iterator.map { case (id, paths) => DuplicateId(id, paths) }.toList
    ValidationReport(dangling.toList, duplicates, findParentCycles(graph))
  }
}
