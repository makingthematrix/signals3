package tools

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path, StandardOpenOption}
import scala.collection.mutable
import scala.util.control.NonFatal
import tools.core.{Fields, FrontmatterEdit, FrontmatterValue, GrepResult, Graph, Parse, Query, Search, SpecIndex, SpecSectionHit, Store, Tokenize, Validate}

/**
 * `tools/spec-graph` - the agent-facing CLI over the repository's spec graph, the Scala
 * counterpart of `node tools/spec.ts` of makingthematrix.github.io. Its subcommands keep the
 * original tool's parameters, output text, and error behavior, so the instructions of the
 * spec-graph skill transfer as-is: `spec_get` is `tools/spec-graph get`, and so on.
 *
 * Errors print `Error: <reason>` to stderr and exit 1; success prints the command's text and
 * exits 0. The root is the current directory unless `--root DIR` leads the arguments.
 *
 * All eight subcommands of the original are implemented. The write commands (`create`, `update`,
 * `delete`) change the spec files; the others only read them.
 */
object SpecGraphCli {

  val Usage: String =
    """Usage: tools/spec-graph [--root DIR] <command> [options]
      |
      |Commands:
      |  search <query>...          [--type T] [--tag T] [--parent ID] [--limit N]
      |  grep <pattern>             [--regex] [--case-sensitive] [--type T] [--tag T]
      |                             [--parent ID] [--depends-on ID] [--limit N] [--offset N]
      |  get <id>
      |  graph <root> --direction D [--depth N] [--edge E]   D: subtree|ancestors|neighbors
      |  create <path> --id ID --type T --title TITLE [--status S] [--parent ID]
      |         [--depends-on CSV] [--references CSV] [--implements CSV] [--covers CSV] [--tags CSV]
      |  update <id> [--set KEY=VALUE]... [--remove KEY]... [--add-list FIELD=CSV]... [--remove-list FIELD=CSV]...
      |  delete <id>
      |  validate
      |
      |--root defaults to the current directory. Finished task-specs (status: done) are
      |skipped by search and grep unless filtered for type task-spec.
      |""".stripMargin

  /** The byte budget of one grep result, as in the original. */
  private val GrepMaxBytes = 48 * 1024

  /** The cap the search limit is clamped to, as in the original. */
  private val MaxSearchLimit = 25

  /** The scaffold headings `spec create` writes per spec type, as in the original. */
  private val ScaffoldHeadings: Map[String, List[String]] = Map(
    "module-design" -> List("Responsibility", "Boundary"),
    "submodule-design" -> List("Responsibility", "Boundary"),
    "architecture-design" -> List("Drivers", "Decisions", "Invariants", "Out of scope"),
    "goal-and-requirements" -> List("Goal", "Scope"),
    "task-spec" -> List("Purpose", "Open items")
  )

  def main(args: Array[String]): Unit = Cli.exit(run(args.toList, Env.system()))

  /** Runs the tool and returns the exit code; the streams and the default root come from the env. */
  def run(args: List[String], env: Env): Int = {
    rootAndCommand(args, env.root) match {
      case Left(error) =>
        env.err.println(s"Error: $error")
        1
      case Right((root, command, rest)) =>
        dispatch(root, command, rest) match {
          case Left(error) =>
            env.err.println(s"Error: $error")
            1
          case Right(text) =>
            env.out.println(text)
            0
        }
    }
  }

  /**
   * Splits the arguments into the root, the command, and the command's arguments. `--root` is
   * only recognized as the first argument, like the original; its value is taken literally.
   */
  private def rootAndCommand(args: List[String], defaultRoot: Path): Either[String, (Path, Option[String], List[String])] = {
    args match {
      case "--root" :: dir :: rest if dir.nonEmpty =>
        Right((Path.of(dir).toAbsolutePath.normalize, rest.headOption, rest.drop(1)))
      case "--root" :: _ => Left("--root needs a directory.")
      case _             => Right((defaultRoot, args.headOption, args.drop(1)))
    }
  }

  private def dispatch(root: Path, command: Option[String], args: List[String]): Either[String, String] = {
    command match {
      case None | Some("help") => Right(Usage)
      case Some("get")       => commandGet(root, args)
      case Some("grep")      => commandGrep(root, args)
      case Some("graph")     => commandGraph(root, args)
      case Some("search")    => commandSearch(root, args)
      case Some("create")    => commandCreate(root, args)
      case Some("update")    => commandUpdate(root, args)
      case Some("delete")    => commandDelete(root, args)
      case Some("validate")  => commandValidate(root, args)
      case Some(other) => Left(s"""Unknown command "$other". Run without arguments for usage.""")
    }
  }

  /** The parsed command line of a subcommand: the flags present, the option values, the positionals. */
  private final case class ParsedArgs(flags: Set[String], options: Map[String, List[String]], names: List[String]) {

    /** The last value of an option - a repeated option keeps all values, and the last one wins. */
    def option(name: String): Option[String] = options.get(name).flatMap(_.lastOption)
  }

  /**
   * Splits the arguments into flags, option values, and positionals. Options are recognized in
   * `--option value` and `--option=value` form; a value option without a value, a flag with one,
   * and an unknown option are errors. A repeated option keeps all its values, in order. The first
   * `--` ends option processing; every argument after it is positional.
   */
  private def parseArgs(args: List[String], flags: Set[String], options: Set[String]): Either[String, ParsedArgs] = {
    def go(rest: List[String], seenFlags: Set[String], seenOptions: Map[String, List[String]], names: List[String], optionsEnded: Boolean): Either[String, ParsedArgs] = {
      rest match {
        case Nil => Right(ParsedArgs(seenFlags, seenOptions, names.reverse))
        case "--" :: tail if !optionsEnded =>
          go(tail, seenFlags, seenOptions, names, optionsEnded = true)
        case arg :: tail if !optionsEnded && arg.startsWith("--") =>
          val eq = arg.indexOf('=')
          val (name, inline) =
            if (eq >= 0) (arg.substring(0, eq), Some(arg.substring(eq + 1))) else (arg, None)
          if (flags.contains(name)) {
            inline match {
              case Some(_) => Left(s"Option '$name' does not take a value")
              case None    => go(tail, seenFlags + name, seenOptions, names, optionsEnded)
            }
          } else if (options.contains(name)) {
            val values = seenOptions.getOrElse(name, Nil)
            inline match {
              case Some(value) => go(tail, seenFlags, seenOptions.updated(name, values :+ value), names, optionsEnded)
              case None =>
                tail match {
                  case value :: tail2 => go(tail2, seenFlags, seenOptions.updated(name, values :+ value), names, optionsEnded)
                  case Nil            => Left(s"Option '$name' needs a value")
                }
            }
          } else Left(s"Unknown option '$name'")
        case arg :: _ if !optionsEnded && arg.startsWith("-") && arg != "-" => Left(s"Unknown option '$arg'")
        case name :: tail => go(tail, seenFlags, seenOptions, name :: names, optionsEnded)
      }
    }
    go(args, Set.empty, Map.empty, Nil, optionsEnded = false)
  }

  private val DecimalNumber = "[+-]?(?:\\d+(?:\\.\\d*)?|\\.\\d+)(?:[eE][+-]?\\d+)?".r
  private val HexNumber = "0[xX]([0-9a-fA-F]+)".r
  private val BinaryNumber = "0[bB]([01]+)".r
  private val OctalNumber = "0[oO]([0-7]+)".r

  /**
   * Parses the finite integral subset of JavaScript's Number conversion, including its whitespace,
   * decimal, exponent, and unsigned hexadecimal, binary, and octal forms. The empty string is zero.
   */
  private def jsInteger(raw: String): Option[Double] = {
    val text = Tokenize.jsTrim(raw)
    val parsed =
      if (text.isEmpty) Some(0.0)
      else {
        text match {
          case DecimalNumber() =>
            try Some(text.toDouble)
            catch { case _: NumberFormatException => None }
          case HexNumber(digits)   => Some(BigInt(digits, 16).toDouble)
          case BinaryNumber(digits) => Some(BigInt(digits, 2).toDouble)
          case OctalNumber(digits) => Some(BigInt(digits, 8).toDouble)
          case _                   => None
        }
      }
    parsed.filter(value => !value.isNaN && !value.isInfinity && value == Math.rint(value))
  }

  /** Applies the original command's default and upper cap without narrowing a huge input first. */
  private def cappedLimit(parsed: Option[Double], default: Int, cap: Int): Int =
    math.min(parsed.getOrElse(default.toDouble), cap.toDouble).toInt

  /** Converts an already validated integral double without wrapping at the Long boundaries. */
  private def saturatedLong(value: Double): Long =
    if (value >= Long.MaxValue.toDouble) Long.MaxValue
    else if (value <= Long.MinValue.toDouble) Long.MinValue
    else value.toLong

  /** Formats a positive integral depth as JavaScript's Number.toString does. */
  private def depthLabel(value: Double): String = {
    val decimal = java.math.BigDecimal.valueOf(value).stripTrailingZeros()
    if (value < 1e21) decimal.toPlainString
    else {
      val digits = decimal.unscaledValue().abs().toString
      val exponent = digits.length - decimal.scale() - 1
      val mantissa =
        if (digits.length == 1) digits else s"${digits.charAt(0)}.${digits.substring(1)}"
      s"${mantissa}e+$exponent"
    }
  }

  /** `spec get <id>` - a spec's identity, its resolved links, and its reverse links. */
  private def commandGet(root: Path, args: List[String]): Either[String, String] = {
    parseArgs(args, flags = Set.empty, options = Set.empty) match {
      case Left(error) => Left(error)
      case Right(parsed) =>
        if (parsed.names.length != 1) Left("spec get needs exactly one spec id.")
        else {
          val id = parsed.names.head
          val graph = new SpecIndex(root).graph
          graph.nodes.get(id) match {
            case None => Left(s"""No spec with id "$id".""")
            case Some(node) =>
              val links = for {
                kind <- Graph.LinkKinds
                target <- Graph.linkTargets(node.frontmatter, kind)
              } yield (kind, target, graph.nodes.get(target).map(_.path))
              val reverseLinks = for {
                kind <- Graph.LinkKinds
                source <- graph.reverseTargets(kind, id)
              } yield (kind, source, graph.nodes.get(source).map(_.path))
              val formatLink = (link: (String, String, Option[String])) =>
                s"  ${link._1} -> ${link._2}${link._3.map(path => s" ($path)").getOrElse(" (missing)")}"
              Right(
                List(
                  s"${node.id} [${node.specType}]${node.title.map(title => s" — $title").getOrElse("")}",
                  s"path: ${node.path}",
                  if (links.nonEmpty) s"links:\n${links.map(formatLink).mkString("\n")}" else "links: (none)",
                  if (reverseLinks.nonEmpty) s"referenced by:\n${reverseLinks.map(formatLink).mkString("\n")}"
                  else "referenced by: (none)"
                ).mkString("\n")
              )
          }
        }
    }
  }

  /** `spec grep <pattern>` - the lines of the specs that match, narrowed by metadata filters. */
  private def commandGrep(root: Path, args: List[String]): Either[String, String] = {
    parseArgs(
      args,
      flags = Set("--regex", "--case-sensitive"),
      options = Set("--type", "--tag", "--parent", "--depends-on", "--limit", "--offset")
    ) match {
      case Left(error) => Left(error)
      case Right(parsed) =>
        if (parsed.names.isEmpty) Left("spec grep needs a pattern.")
        else if (parsed.names.length > 1) Left("spec grep takes one pattern.")
        else {
          val limitRaw = parsed.option("--limit")
          val offsetRaw = parsed.option("--offset")
          val parsedLimit = limitRaw.flatMap(jsInteger)
          val parsedOffset = offsetRaw.flatMap(jsInteger)
          if (limitRaw.isDefined && parsedLimit.forall(_ <= 0))
            Left("--limit must be a positive integer.")
          else if (offsetRaw.isDefined && parsedOffset.forall(_ < 0))
            Left("--offset must be a nonnegative integer.")
          else {
            val limit = cappedLimit(parsedLimit, Query.DefaultGrepLimit, Query.DefaultGrepLimit)
            val offset = parsedOffset.map(saturatedLong).getOrElse(0L)
            val filters = Query.SpecFilters(
              specType = parsed.option("--type"),
              tag = parsed.option("--tag"),
              parent = parsed.option("--parent"),
              dependsOn = parsed.option("--depends-on")
            )
            val options = Query.GrepOptions(
              pattern = parsed.names.head,
              regex = parsed.flags.contains("--regex"),
              ignoreCase = !parsed.flags.contains("--case-sensitive"),
              limit = Some(limit),
              offset = offset,
              maxBytes = GrepMaxBytes.toLong,
              filters = filters
            )
            val result =
              try Right(Query.grepSpecs(new SpecIndex(root).contentEntries, options))
              catch {
                case NonFatal(e) => Left(s"Invalid search pattern: ${e.getMessage}")
              }
            result.map(formatGrepOutput)
          }
        }
    }
  }

  /** The text of a grep result: the header, the matches, and the continuation line when paged. */
  private def formatGrepOutput(result: GrepResult): String = {
    val header =
      if (result.matches.isEmpty) "No matches."
      else s"${result.matches.length} match(es)${if (result.truncated) " (truncated)" else ""}:"
    val body = result.matches.map(Query.formatGrepMatch).mkString("\n")
    val continuation = result.nextOffset match {
      case Some(next) =>
        s"More matches: repeat spec grep with the same filters and --offset $next, or narrow the search."
      case None => ""
    }
    List(s"$header\n$body".stripTrailing, continuation).filter(_.nonEmpty).mkString("\n")
  }

  /** `spec graph <root> --direction D [--depth N] [--edge E]` - a bounded slice of the graph. */
  private def commandGraph(root: Path, args: List[String]): Either[String, String] = {
    parseArgs(args, flags = Set.empty, options = Set("--direction", "--depth", "--edge")) match {
      case Left(error) => Left(error)
      case Right(parsed) =>
        val direction = parsed.option("--direction")
        val depthRaw = parsed.option("--depth")
        val parsedDepth = depthRaw.flatMap(jsInteger)
        val edge = parsed.option("--edge")
        if (parsed.names.length != 1) Left("spec graph needs exactly one root id.")
        else if (direction.isEmpty || !Query.SliceDirections.contains(direction.get))
          Left(s"--direction must be one of: ${Query.SliceDirections.mkString(", ")}.")
        else if (edge.isDefined && !Graph.LinkKinds.contains(edge.get))
          Left(s"--edge must be one of: ${Graph.LinkKinds.mkString(", ")}.")
        else if (depthRaw.isDefined && parsedDepth.forall(_ <= 0))
          Left("--depth must be a positive integer.")
        else {
          val rootId = parsed.names.head
          val graph = new SpecIndex(root).graph
          if (!graph.nodes.contains(rootId)) Left(s"""No spec with id "$rootId".""")
          else {
            val depth = parsedDepth.map(saturatedLong)
            val depthText = parsedDepth.map(depthLabel).getOrElse("1")
            val slice = Query.graphSlice(graph, Query.SliceOptions(rootId, depth, direction.get, edge))
            val nodeLines = slice.nodes.map { node =>
              s"  ${node.id} [${node.specType}]${node.title.map(title => s" — $title").getOrElse("")} (${node.path})"
            }
            val edgeLines = slice.edges.map(edge => s"  ${edge.from} --${edge.kind}--> ${edge.to}")
            val missingLines =
              if (slice.missing.nonEmpty) List(s"missing targets: ${slice.missing.mkString(", ")}") else Nil
            Right(
              (List(
                s"""Slice of "$rootId" (${direction.get}, depth $depthText):""",
                s"nodes (${slice.nodes.length}):"
              ) ++ nodeLines ++ List(s"edges (${slice.edges.length}):") ++ edgeLines ++ missingLines).mkString("\n")
            )
          }
        }
    }
  }

  /** `spec search <query>...` - the sections that answer the query, ranked by words. */
  private def commandSearch(root: Path, args: List[String]): Either[String, String] = {
    parseArgs(args, flags = Set.empty, options = Set("--type", "--tag", "--parent", "--limit")) match {
      case Left(error) => Left(error)
      case Right(parsed) =>
        if (parsed.names.isEmpty) Left("spec search needs at least one query phrasing.")
        else {
          val queries = parsed.names.map(Tokenize.jsTrim).filter(_.nonEmpty)
          if (queries.isEmpty) Left("spec search needs a non-empty query.")
          else {
            val limitRaw = parsed.option("--limit")
            val parsedLimit = limitRaw.flatMap(jsInteger)
            if (limitRaw.isDefined && parsedLimit.forall(_ <= 0))
              Left("--limit must be a positive integer.")
            else {
              val limit = cappedLimit(parsedLimit, Search.DefaultSpecSearchLimit, MaxSearchLimit)
              val filters = Query.SpecFilters(
                specType = parsed.option("--type"),
                tag = parsed.option("--tag"),
                parent = parsed.option("--parent")
              )
              val index = Search.indexSections(new SpecIndex(root).contentEntries)
              val result = Search.searchSpecs(index, queries, Some(limit), filters)
              if (result.hits.isEmpty) {
                Right(
                  "No matching sections. spec search matches words, not meaning: retry with the words a spec would use, or use spec grep for an exact pattern."
                )
              } else {
                val hitLine = (hit: SpecSectionHit) => {
                  val where = if (hit.heading.nonEmpty) s"${hit.title} › ${hit.heading}" else hit.title
                  val snippet = if (hit.snippet.nonEmpty) s" — ${hit.snippet}" else ""
                  val words = if (hit.matched < hit.terms) s" (${hit.matched}/${hit.terms} words)" else ""
                  s"${hit.path}:${hit.line}  $where$snippet$words"
                }
                Right(
                  s"${result.hits.length} of ${result.total} matching section(s), best first:\n${result.hits.map(hitLine).mkString("\n")}"
                )
              }
            }
          }
        }
    }
  }

  /** The scaffold body of a new spec: the headings of its type, separated by blank lines. */
  private def scaffoldBody(specType: String): String = {
    ScaffoldHeadings.get(specType) match {
      case Some(headings) if headings.nonEmpty => headings.map(heading => s"## $heading\n").mkString("\n")
      case _                                   => ""
    }
  }

  /** Splits a comma-separated value into its trimmed, non-empty entries. */
  private def csv(value: String): List[String] =
    value.split(",").toList.map(Tokenize.jsTrim).filter(_.nonEmpty)

  /** The entries of a repeated list option; an option given but empty is an error. */
  private def listValue(values: List[String], field: String): Either[String, List[String]] = {
    if (values.isEmpty) Right(Nil)
    else {
      val entries = values.flatMap(csv)
      if (entries.isEmpty) Left(s"--$field needs at least one id.")
      else Right(entries)
    }
  }

  /** The list fields of `spec create`, in the original's order, with their values. */
  private def createListFields(parsed: ParsedArgs): Either[String, List[(String, List[String])]] = {
    val options = List(
      "--depends-on" -> Fields.DependsOn,
      "--references" -> Fields.References,
      "--implements" -> Fields.Implements,
      "--covers" -> Fields.Covers,
      "--tags" -> Fields.Tags
    )
    val collected = mutable.ListBuffer[(String, List[String])]()
    var error: Option[String] = None
    val iterator = options.iterator
    while (error.isEmpty && iterator.hasNext) {
      val (option, field) = iterator.next()
      listValue(parsed.options.getOrElse(option, Nil), field) match {
        case Left(message) => error = Some(message)
        case Right(values) => if (values.nonEmpty) collected += ((field, values))
      }
    }
    error match {
      case Some(message) => Left(message)
      case None          => Right(collected.toList)
    }
  }

  /** `spec create <path> --id ID --type T --title TITLE [...]` - a new spec with scaffolded frontmatter. */
  private def commandCreate(root: Path, args: List[String]): Either[String, String] = {
    parseArgs(
      args,
      flags = Set.empty,
      options = Set(
        "--id", "--type", "--title", "--status", "--parent",
        "--depends-on", "--references", "--implements", "--covers", "--tags"
      )
    ) match {
      case Left(error) => Left(error)
      case Right(parsed) =>
        if (parsed.names.length != 1) Left("spec create needs exactly one path.")
        else {
          val path = parsed.names.head
          val id = parsed.option("--id")
          val specType = parsed.option("--type")
          val title = parsed.option("--title")
          val status = parsed.option("--status")
          if (id.isEmpty) Left("spec create needs --id.")
          else if (specType.isEmpty || !Parse.SpecTypes.contains(specType.get))
            Left(s"--type must be one of: ${Parse.SpecTypes.mkString(", ")}.")
          else if (title.isEmpty) Left("spec create needs --title.")
          else if (status.isDefined && !Parse.SpecStatuses.contains(status.get))
            Left(s"--status must be one of: ${Parse.SpecStatuses.mkString(", ")}.")
          else {
            Store.resolveSpecPath(root, path) match {
              case Left(error) => Left(error)
              case Right((rel, abs)) =>
                val index = new SpecIndex(root)
                if (Files.exists(abs)) Left(s"File already exists: $rel")
                else if (index.graph.nodes.contains(id.get)) Left(s"""Spec id "${id.get}" is already in use.""")
                else {
                  createListFields(parsed) match {
                    case Left(error) => Left(error)
                    case Right(listFields) =>
                      val fields = mutable.ListBuffer[(String, FrontmatterValue)]()
                      fields += ((Fields.Id, FrontmatterValue.Scalar(id.get)))
                      fields += ((Fields.Type, FrontmatterValue.Scalar(specType.get)))
                      status.foreach(value => fields += ((Fields.Status, FrontmatterValue.Scalar(value))))
                      fields += ((Fields.Title, FrontmatterValue.Scalar(title.get)))
                      parsed.option("--parent").foreach { value =>
                        fields += ((Fields.Parent, FrontmatterValue.Scalar(value)))
                      }
                      for ((field, values) <- listFields) {
                        fields += ((field, FrontmatterValue.Items(values)))
                      }
                      val content = s"${Parse.serializeFrontmatter(fields.toList)}\n${scaffoldBody(specType.get)}"
                      if (!Parse.isSpec(Parse.parseFile(content).frontmatter)) {
                        Left(
                          s"Refusing to write $rel: the frontmatter would not be a spec (id and type must be non-empty)."
                        )
                      } else {
                        try {
                          Files.createDirectories(abs.getParent)
                          Files.write(
                            abs,
                            content.getBytes(StandardCharsets.UTF_8),
                            StandardOpenOption.CREATE_NEW,
                            StandardOpenOption.WRITE
                          )
                          Right(s"Created $rel (id: ${id.get}).")
                        } catch {
                          case NonFatal(e) => Left(s"Failed to write $rel: ${e.getMessage}")
                        }
                      }
                  }
                }
            }
          }
        }
    }
  }

  /** The FIELD=VALUE pairs of a repeated `--add-list`/`--remove-list` option, accumulated per field. */
  private def pairsOf(parsed: ParsedArgs, option: String): Either[String, Map[String, List[String]]] = {
    val pairs = mutable.LinkedHashMap[String, mutable.ListBuffer[String]]()
    var error: Option[String] = None
    val iterator = parsed.options.getOrElse(option, Nil).iterator
    while (error.isEmpty && iterator.hasNext) {
      val entry = iterator.next()
      val at = entry.indexOf('=')
      if (at <= 0) error = Some(s"Needs FIELD=VALUE, got: $entry")
      else {
        val field = entry.substring(0, at)
        if (!Fields.ListFields.contains(field)) {
          error = Some(s"""Unknown list field "$field" (expected one of: ${Fields.ListFields.mkString(", ")}).""")
        } else {
          pairs.getOrElseUpdate(field, mutable.ListBuffer[String]()) ++= csv(entry.substring(at + 1))
        }
      }
    }
    error match {
      case Some(message) => Left(message)
      case None          => Right(pairs.iterator.map { case (field, values) => field -> values.toList }.toMap)
    }
  }

  /** `spec update <id> [--set KEY=VALUE]... [--remove KEY]... [--add-list FIELD=CSV]... [--remove-list FIELD=CSV]...` */
  private def commandUpdate(root: Path, args: List[String]): Either[String, String] = {
    parseArgs(args, flags = Set.empty, options = Set("--set", "--remove", "--add-list", "--remove-list")) match {
      case Left(error) => Left(error)
      case Right(parsed) =>
        if (parsed.names.length != 1) Left("spec update needs exactly one spec id.")
        else {
          val id = parsed.names.head
          val index = new SpecIndex(root)
          index.recordForId(id) match {
            case None => Left(s"""No spec with id "$id".""")
            case Some(record) =>
              val set = mutable.LinkedHashMap[String, String]()
              var error: Option[String] = None
              val setIterator = parsed.options.getOrElse("--set", Nil).iterator
              while (error.isEmpty && setIterator.hasNext) {
                val entry = setIterator.next()
                val at = entry.indexOf('=')
                if (at <= 0) error = Some(s"--set needs KEY=VALUE, got: $entry")
                else set(entry.substring(0, at)) = entry.substring(at + 1)
              }
              error match {
                case Some(message) => Left(message)
                case None =>
                  pairsOf(parsed, "--add-list") match {
                    case Left(message) => Left(message)
                    case Right(addList) =>
                      pairsOf(parsed, "--remove-list") match {
                        case Left(message) => Left(message)
                        case Right(removeList) =>
                          val edit = FrontmatterEdit(
                            set = set.toList,
                            remove = parsed.options.getOrElse("--remove", Nil),
                            addList = addList,
                            removeList = removeList
                          )
                          Parse.updateFrontmatterText(record.content, edit) match {
                            case Left(message) => Left(message)
                            case Right(content) =>
                              try {
                                Files.write(record.abs, content.getBytes(StandardCharsets.UTF_8))
                                Right(s"Updated frontmatter of ${record.rel} (id: $id).")
                              } catch {
                                case NonFatal(e) => Left(s"Failed to write ${record.rel}: ${e.getMessage}")
                              }
                          }
                      }
                  }
              }
          }
        }
    }
  }

  /** `spec delete <id>` - removes the spec file with the given id. */
  private def commandDelete(root: Path, args: List[String]): Either[String, String] = {
    parseArgs(args, flags = Set.empty, options = Set.empty) match {
      case Left(error) => Left(error)
      case Right(parsed) =>
        if (parsed.names.length != 1) Left("spec delete needs exactly one spec id.")
        else {
          val id = parsed.names.head
          val index = new SpecIndex(root)
          index.pathForId(id) match {
            case None => Left(s"""No spec with id "$id".""")
            case Some(path) =>
              try {
                Files.delete(index.absPath(path))
                Right(s"Deleted $path (id: $id).")
              } catch {
                case NonFatal(e) => Left(s"Failed to delete $path: ${e.getMessage}")
              }
          }
        }
    }
  }

  /** `spec validate` - dangling links, duplicate ids, and parent cycles. */
  private def commandValidate(root: Path, args: List[String]): Either[String, String] = {
    if (args.nonEmpty) Left("spec validate takes no arguments.")
    else {
      val report = Validate.validateGraph(new SpecIndex(root).graph)
      if (Validate.isValid(report)) Right("Spec-graph is valid: no issues found.")
      else {
        val sections = mutable.ListBuffer[String]()
        if (report.duplicateIds.nonEmpty) {
          sections += s"Duplicate ids (${report.duplicateIds.length}):\n" +
            report.duplicateIds.map(d => s"  ${d.id}: ${d.paths.mkString(", ")}").mkString("\n")
        }
        if (report.danglingLinks.nonEmpty) {
          sections += s"Dangling links (${report.danglingLinks.length}):\n" +
            report.danglingLinks.map(d => s"  ${d.from} (${d.fromPath}) --${d.kind}--> ${d.target} [missing]").mkString("\n")
        }
        if (report.parentCycles.nonEmpty) {
          sections += s"Parent cycles (${report.parentCycles.length}):\n" +
            report.parentCycles.map(c => s"  ${c.ids.mkString(" -> ")} -> ${c.ids.head}").mkString("\n")
        }
        Right(sections.toList.mkString("\n\n"))
      }
    }
  }
}
