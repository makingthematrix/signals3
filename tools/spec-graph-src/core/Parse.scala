package tools.core

import java.io.{StringReader, StringWriter}
import org.yaml.snakeyaml.{DumperOptions, LoaderOptions, Yaml}
import org.yaml.snakeyaml.constructor.SafeConstructor
import org.yaml.snakeyaml.nodes.{MappingNode, Node, NodeTuple, ScalarNode, SequenceNode, Tag}
import org.yaml.snakeyaml.representer.Representer
import scala.jdk.CollectionConverters.*
import scala.util.control.NonFatal

/** A frontmatter value: a single string or a list of strings - the flat schema specs use. */
enum FrontmatterValue {
  case Scalar(value: String)
  case Items(values: List[String])
}

/** The frontmatter of a spec file: field name to value. */
type Frontmatter = Map[String, FrontmatterValue]

/** The field names of the spec frontmatter and the groups they form. */
object Fields {
  val Id = "id"
  val Type = "type"
  val Status = "status"
  val Title = "title"
  val Parent = "parent"
  val DependsOn = "depends-on"
  val References = "references"
  val Implements = "implements"
  val Covers = "covers"
  val Tags = "tags"

  val RequiredFields: List[String] = List(Id, Type, Title)
  val IdentityFields: List[String] = List(Id, Type)
  val SingleLinkFields: List[String] = List(Parent)
  val ListLinkFields: List[String] = List(DependsOn, References, Implements)
  val ListFields: List[String] = ListLinkFields :+ Covers :+ Tags
  val FieldOrder: List[String] = List(Id, Type, Status, Title) ++ SingleLinkFields ++ ListFields
}

/** The result of splitting a file into its frontmatter text and its body. */
private[core] final case class SplitFrontmatter(fmText: Option[String], body: String)

/** A parsed markdown file: its frontmatter (None when absent or invalid) and its body. */
final case class ParsedFile(frontmatter: Option[Frontmatter], body: String)

/** An edit of a spec file's frontmatter, as `spec update` builds it. */
final case class FrontmatterEdit(
    set: List[(String, String)] = Nil,
    remove: List[String] = Nil,
    addList: Map[String, List[String]] = Map.empty,
    removeList: Map[String, List[String]] = Map.empty
)

/**
 * The frontmatter reader and writer - a port of `tools/core/parse.ts` of makingthematrix.github.io.
 *
 * Unlike the TypeScript original, which loads YAML into JavaScript values, the reading happens
 * at the SnakeYAML node level: a scalar's raw text is its value, whatever YAML 1.1 would resolve
 * it to (`yes` stays `yes`, `123` stays `123`), which matches the YAML 1.2 reading of the
 * original. Comment processing is switched on so updates round-trip comments; when a value node
 * is replaced, its comments are copied to the new node - without that, an end-of-line comment on
 * an edited line would be lost, where the original keeps it.
 */
object Parse {
  val SpecTypes: List[String] =
    List("goal-and-requirements", "architecture-design", "module-design", "submodule-design", "task-spec")
  val SpecStatuses: List[String] = List("draft", "active", "stale", "done", "deprecated")

  private val Fence = "---"
  private val Bom = "\uFEFF"

  /** A fresh Yaml for one parse - SnakeYAML instances are not thread-safe, and tests may run in parallel. */
  private def newYaml(): Yaml = {
    val loaderOptions = new LoaderOptions()
    loaderOptions.setProcessComments(true)
    val dumperOptions = new DumperOptions()
    dumperOptions.setProcessComments(true)
    dumperOptions.setWidth(1000) // the npm writer's lineWidth: 0 - never wrap
    new Yaml(new SafeConstructor(loaderOptions), new Representer(dumperOptions), dumperOptions, loaderOptions)
  }

  /**
   * Splits the content into the frontmatter text between the first two `---` lines and the body.
   * Without an opening fence, or without a closing one, there is no frontmatter and the body is
   * the whole content. A leading BOM is stripped for the split; the body keeps its line endings.
   */
  private[core] def splitFrontmatter(content: String): SplitFrontmatter = {
    val normalized = if (content.startsWith(Bom)) content.substring(1) else content
    val lines = normalized.split("\n", -1).toList
    if (lines.headOption.exists(line => Tokenize.jsTrim(line) != Fence)) SplitFrontmatter(None, content)
    else {
      val end = lines.zipWithIndex.collectFirst {
        case (line, index) if index > 0 && Tokenize.jsTrim(line) == Fence => index
      }
      end match {
        case None => SplitFrontmatter(None, content)
        case Some(at) =>
          val body = lines.drop(at + 1).mkString("\n")
          val fmText = lines.slice(1, at).map(line => if (line.endsWith("\r")) line.dropRight(1) else line).mkString("\n")
          SplitFrontmatter(Some(fmText), body)
      }
    }
  }

  /**
   * Parses a markdown file. A file without a frontmatter fence, or whose frontmatter is not
   * valid YAML, has no frontmatter - and then the body is the whole content, as in the original.
   */
  def parseFile(content: String): ParsedFile = {
    val split = splitFrontmatter(content)
    split.fmText match {
      case None => ParsedFile(None, split.body)
      case Some(fmText) =>
        try {
          val node = newYaml().compose(new StringReader(fmText))
          ParsedFile(toFrontmatter(node), split.body)
        } catch {
          case _: Exception => ParsedFile(None, content)
        }
    }
  }

  /**
   * Whether any mapping in the node tree has duplicate scalar keys. Tracking node identity keeps
   * recursive YAML aliases from making the validation loop forever.
   */
  private def hasDuplicateKeys(node: Node): Boolean = {
    val seen = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap[Node, java.lang.Boolean]())

    def loop(current: Node): Boolean = {
      if (current == null || !seen.add(current)) false
      else
        current match {
          case map: MappingNode =>
            val allKeys = map.getValue.asScala.toList.flatMap { tuple =>
              tuple.getKeyNode match {
                case scalar: ScalarNode => Some(scalar.getValue)
                case _                  => None
              }
            }
            allKeys.distinct.length != allKeys.length || map.getValue.asScala.exists { tuple =>
              loop(tuple.getKeyNode) || loop(tuple.getValueNode)
            }
          case seq: SequenceNode => seq.getValue.asScala.exists(loop)
          case _                 => false
        }
    }

    loop(node)
  }

  /**
   * Converts a composed YAML node to the flat frontmatter model. An empty document is an empty
   * frontmatter; a document whose root is not a mapping is no frontmatter at all. Null values
   * are skipped, sequences become lists of their scalar items, and nested mappings are dropped -
   * the frontmatter schema is flat.
   */
  private def toFrontmatter(node: Node): Option[Frontmatter] = {
    node match {
      case null => Some(Map.empty)
      case map: MappingNode =>
        // SnakeYAML only checks duplicate keys when constructing objects, so the check happens
        // here, at the node level, like the npm reader's rejection of the whole document.
        if (hasDuplicateKeys(map)) None
        else {
          val entries = map.getValue.asScala.toList.flatMap { tuple =>
            val key = tuple.getKeyNode match {
              case scalar: ScalarNode => Some(scalar.getValue)
              case _                  => None
            }
            val value = tuple.getValueNode match {
              case scalar: ScalarNode =>
                if (scalar.getTag == Tag.NULL) None else Some(FrontmatterValue.Scalar(scalar.getValue))
              case seq: SequenceNode =>
                val items = seq.getValue.asScala.toList.flatMap {
                  case scalar: ScalarNode => if (scalar.getTag == Tag.NULL) None else Some(scalar.getValue)
                  case _                  => None
                }
                Some(FrontmatterValue.Items(items))
              case _ => None
            }
            (key, value) match {
              case (Some(k), Some(v)) => Some(k -> v)
              case _                  => None
            }
          }
          Some(entries.toMap)
        }
      case _ => None
    }
  }

  /** The scalar value of a field, when it is a non-empty string. */
  def scalar(fm: Frontmatter, key: String): Option[String] =
    fm.get(key) match {
      case Some(FrontmatterValue.Scalar(value)) if value.nonEmpty => Some(value)
      case _                                                      => None
    }

  /** The list value of a field: the items of a list, a single scalar as a one-element list, else empty. */
  def list(fm: Frontmatter, key: String): List[String] =
    fm.get(key) match {
      case Some(FrontmatterValue.Items(values))         => values
      case Some(FrontmatterValue.Scalar(value)) if value.nonEmpty => List(value)
      case _                                            => Nil
    }

  /** Whether the frontmatter makes the file a spec: it carries a non-empty id and type. */
  def isSpec(fm: Option[Frontmatter]): Boolean =
    fm.exists(frontmatter => Fields.IdentityFields.forall(key => scalar(frontmatter, key).isDefined))

  // The write path - serializeFrontmatter for `spec create`, updateFrontmatterText for `spec update`.

  private val Crlf = "\r\n"

  private def scalarNode(value: String): ScalarNode =
    new ScalarNode(Tag.STR, value, null, null, DumperOptions.ScalarStyle.PLAIN)

  private def seqNode(values: List[String]): SequenceNode =
    new SequenceNode(
      Tag.SEQ,
      new java.util.ArrayList[Node](values.map(scalarNode).asJava),
      DumperOptions.FlowStyle.FLOW
    )

  private def serialize(node: Node): String = {
    val writer = new StringWriter()
    newYaml().serialize(node, writer)
    writer.toString
  }

  /**
   * Serializes a frontmatter to its fence block, in the given field order, dropping empty
   * scalars and lists, with the lists in flow style - the format the original's writer produces.
   */
  def serializeFrontmatter(fields: List[(String, FrontmatterValue)]): String = {
    val clean = fields.filter {
      case (_, FrontmatterValue.Scalar(value)) => value.nonEmpty
      case (_, FrontmatterValue.Items(values)) => values.nonEmpty
    }
    if (clean.isEmpty) s"$Fence\n$Fence\n"
    else {
      val map = new MappingNode(Tag.MAP, new java.util.ArrayList[NodeTuple](), DumperOptions.FlowStyle.BLOCK)
      for ((key, value) <- clean) {
        val node = value match {
          case FrontmatterValue.Scalar(scalar) => scalarNode(scalar)
          case FrontmatterValue.Items(values)  => seqNode(values)
        }
        map.getValue.add(new NodeTuple(scalarNode(key), node))
      }
      s"$Fence\n${serialize(map)}$Fence\n"
    }
  }

  /** The index of the tuple with the given scalar key, when present. */
  private def findTuple(map: MappingNode, key: String): Option[Int] = {
    val index = map.getValue.asScala.indexWhere { tuple =>
      tuple.getKeyNode match {
        case scalar: ScalarNode => scalar.getValue == key
        case _                  => false
      }
    }
    if (index == -1) None else Some(index)
  }

  /** Copies a node's comments to another - an edited line keeps its end-of-line comment. */
  private def copyComments(from: Node, to: Node): Unit = {
    to.setBlockComments(from.getBlockComments)
    to.setInLineComments(from.getInLineComments)
    to.setEndComments(from.getEndComments)
  }

  /** Sets a key to a new value node, in place when the key exists, appended otherwise. */
  private def setNode(map: MappingNode, key: String, value: Node): Unit = {
    findTuple(map, key) match {
      case Some(index) =>
        val tuples = map.getValue.asScala
        copyComments(tuples(index).getValueNode, value)
        tuples(index) = new NodeTuple(tuples(index).getKeyNode, value)
      case None =>
        map.getValue.add(new NodeTuple(scalarNode(key), value))
    }
  }

  private def deleteNode(map: MappingNode, key: String): Unit = {
    findTuple(map, key).foreach(index => map.getValue.remove(index))
    ()
  }

  /** The current list value of a key: the sequence's scalar items, or a single scalar. */
  private def docList(map: MappingNode, key: String): List[String] = {
    findTuple(map, key) match {
      case None => Nil
      case Some(index) =>
        map.getValue.asScala(index).getValueNode match {
          case seq: SequenceNode =>
            seq.getValue.asScala.toList.flatMap {
              case scalar: ScalarNode => if (scalar.getTag == Tag.NULL) None else Some(scalar.getValue)
              case _                  => None
            }
          case scalar: ScalarNode =>
            if (scalar.getTag == Tag.NULL || scalar.getValue == null || scalar.getValue.isEmpty) Nil
            else List(scalar.getValue)
          case _ => Nil
        }
    }
  }

  /** The current scalar value of a key, when it is a non-empty scalar. */
  private def docScalar(map: MappingNode, key: String): Option[String] = {
    findTuple(map, key) match {
      case Some(index) =>
        map.getValue.asScala(index).getValueNode match {
          case scalar: ScalarNode
              if scalar.getTag != Tag.NULL && scalar.getValue != null && scalar.getValue.nonEmpty =>
            Some(scalar.getValue)
          case _ => None
        }
      case None => None
    }
  }

  /** Forces every top-level list into flow style, as the original's inlineLists does. */
  private def inlineLists(map: MappingNode): Unit = {
    map.getValue.asScala.foreach { tuple =>
      tuple.getValueNode match {
        case seq: SequenceNode => seq.setFlowStyle(DumperOptions.FlowStyle.FLOW)
        case _                 => ()
      }
    }
  }

  private def lineEnding(text: String): String = {
    val first = text.indexOf('\n')
    if (first > 0 && text.charAt(first - 1) == '\r') Crlf else "\n"
  }

  /**
   * Applies an edit to a file's frontmatter and returns the rewritten file content, or the error.
   * The body is never touched; the frontmatter is re-serialized with flow lists, in the file's
   * line ending, with a leading BOM kept. The id and the type are protected: they can neither be
   * renamed nor removed, and an update that would leave them invalid is refused.
   */
  def updateFrontmatterText(fileText: String, edit: FrontmatterEdit): Either[String, String] = {
    val split = splitFrontmatter(fileText)
    split.fmText match {
      case None => Left("File has no frontmatter to update.")
      case Some(fmText) =>
        val composed =
          try Option(newYaml().compose(new StringReader(fmText)))
          catch { case NonFatal(_) => None }
        composed match {
          case None => Left("File frontmatter is not valid YAML.")
          case Some(node) =>
            node match {
              case map: MappingNode if !hasDuplicateKeys(map) => updateMapping(fileText, split.body, map, edit)
              case _                                          => Left("File frontmatter is not valid YAML.")
            }
        }
    }
  }

  private def updateMapping(
      fileText: String,
      body: String,
      map: MappingNode,
      edit: FrontmatterEdit
  ): Either[String, String] = {
    var error: Option[String] = None
    val setIterator = edit.set.iterator
    while (error.isEmpty && setIterator.hasNext) {
      val (key, value) = setIterator.next()
      if (key == Fields.Id) error = Some("Cannot rename a spec's id via set.")
      else if (Fields.ListFields.contains(key)) {
        error = Some(s"Use addList/removeList to edit the list field \"$key\".")
      } else setNode(map, key, scalarNode(value))
    }
    val removeIterator = edit.remove.iterator
    while (error.isEmpty && removeIterator.hasNext) {
      val key = removeIterator.next()
      if (Fields.IdentityFields.contains(key)) error = Some(s"Cannot remove protected field \"$key\".")
      else deleteNode(map, key)
    }
    val fieldsIterator = Fields.ListFields.iterator
    while (error.isEmpty && fieldsIterator.hasNext) {
      val field = fieldsIterator.next()
      edit.addList.get(field).filter(_.nonEmpty).foreach { add =>
        setNode(map, field, seqNode((docList(map, field) ++ add).distinct))
      }
      edit.removeList.get(field).filter(_.nonEmpty).foreach { remove =>
        val next = docList(map, field).filterNot(remove.contains)
        if (next.nonEmpty) setNode(map, field, seqNode(next))
        else deleteNode(map, field)
      }
    }
    error match {
      case Some(message) => Left(message)
      case None =>
        if (Fields.IdentityFields.exists(field => docScalar(map, field).isEmpty)) {
          Left("Update would leave the file without a valid id and type.")
        } else {
          inlineLists(map)
          val block = s"$Fence\n${serialize(map)}$Fence\n"
          val rewritten = if (lineEnding(fileText) == Crlf) block.replace("\n", Crlf) else block
          Right(s"${if (fileText.startsWith(Bom)) Bom else ""}$rewritten$body")
        }
    }
  }
}
