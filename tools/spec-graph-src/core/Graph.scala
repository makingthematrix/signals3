package tools.core

import scala.collection.immutable.VectorMap
import scala.collection.mutable

/** One spec in the graph: its identity, its path, and its frontmatter. */
final case class SpecNode(id: String, specType: String, title: Option[String], path: String, frontmatter: Frontmatter)

/** A link between two specs: from, to, and the link kind (a field name). */
final case class SpecEdge(from: String, to: String, kind: String)

/** A spec file as the graph builder sees it: its root-relative path and its frontmatter. */
final case class SpecFileEntry(path: String, frontmatter: Frontmatter)

/**
 * The spec graph - a port of `tools/core/graph.ts` of makingthematrix.github.io.
 *
 * `nodes` and `duplicateIds` are insertion-ordered (VectorMap): the walk order decides which
 * node a duplicated id resolves to and the order reports list things in, and the original's
 * Map preserves insertion order, too. The adjacency maps are only ever looked up by key.
 */
final case class SpecGraph(
    nodes: Map[String, SpecNode],
    edges: List[SpecEdge],
    forward: Map[String, Map[String, List[String]]],
    reverse: Map[String, Map[String, List[String]]],
    duplicateIds: Map[String, List[String]]
) {

  /** The targets of the given link kind leaving the given node. */
  def forwardTargets(kind: String, id: String): List[String] =
    forward.get(kind).flatMap(_.get(id)).getOrElse(Nil)

  /** The sources of the given link kind pointing at the given node. */
  def reverseTargets(kind: String, id: String): List[String] =
    reverse.get(kind).flatMap(_.get(id)).getOrElse(Nil)
}

object Graph {

  /** The link kinds, in the order the original lists them: the single link, then the link lists. */
  val LinkKinds: List[String] = Fields.SingleLinkFields ++ Fields.ListLinkFields

  /** The targets of a link kind in a frontmatter: the scalar of a single link, the list of a link list. */
  def linkTargets(fm: Frontmatter, kind: String): List[String] =
    if (Fields.SingleLinkFields.contains(kind)) Parse.scalar(fm, kind).toList
    else Parse.list(fm, kind)

  /**
   * Builds the graph of the given spec files. The first file with an id wins the node; every
   * file with an id is remembered for the duplicate-id report. Files without an id or a type
   * are not specs and are skipped.
   */
  def buildGraph(entries: List[SpecFileEntry]): SpecGraph = {
    val nodes = mutable.LinkedHashMap[String, SpecNode]()
    val pathsById = mutable.LinkedHashMap[String, mutable.ListBuffer[String]]()
    for (entry <- entries) {
      val id = Parse.scalar(entry.frontmatter, Fields.Id)
      val specType = Parse.scalar(entry.frontmatter, Fields.Type)
      (id, specType) match {
        case (Some(nodeId), Some(nodeType)) =>
          pathsById.getOrElseUpdate(nodeId, mutable.ListBuffer[String]()) += entry.path
          if (!nodes.contains(nodeId)) {
            nodes(nodeId) = SpecNode(
              nodeId,
              nodeType,
              Parse.scalar(entry.frontmatter, Fields.Title),
              entry.path,
              entry.frontmatter
            )
          }
        case _ => ()
      }
    }

    val forward = mutable.LinkedHashMap[String, mutable.LinkedHashMap[String, mutable.ListBuffer[String]]]()
    val reverse = mutable.LinkedHashMap[String, mutable.LinkedHashMap[String, mutable.ListBuffer[String]]]()
    LinkKinds.foreach { kind =>
      forward(kind) = mutable.LinkedHashMap[String, mutable.ListBuffer[String]]()
      reverse(kind) = mutable.LinkedHashMap[String, mutable.ListBuffer[String]]()
    }
    val edges = mutable.ListBuffer[SpecEdge]()
    for (node <- nodes.values; kind <- LinkKinds; target <- linkTargets(node.frontmatter, kind)) {
      edges += SpecEdge(node.id, target, kind)
      forward(kind).getOrElseUpdate(node.id, mutable.ListBuffer[String]()) += target
      reverse(kind).getOrElseUpdate(target, mutable.ListBuffer[String]()) += node.id
    }

    val duplicateIds = mutable.LinkedHashMap[String, List[String]]()
    for ((id, paths) <- pathsById if paths.length > 1) duplicateIds(id) = paths.toList

    SpecGraph(
      nodes = VectorMap.from(nodes),
      edges = edges.toList,
      forward = forward.iterator.map { case (kind, byId) =>
        kind -> byId.iterator.map { case (id, targets) => id -> targets.toList }.toMap
      }.toMap,
      reverse = reverse.iterator.map { case (kind, byId) =>
        kind -> byId.iterator.map { case (id, sources) => id -> sources.toList }.toMap
      }.toMap,
      duplicateIds = VectorMap.from(duplicateIds)
    )
  }
}
