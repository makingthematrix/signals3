package scripts

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path}
import scala.jdk.CollectionConverters.*

/**
	* `scripts/doc-refs` - checks the `File.scala:NNN` references in the markdown files of the repository
	* against the sources: the referenced file must exist under the source trees, the line must be inside
	* it, and - unless `--loose` is given - one of the identifiers named next to the reference must appear
	* on that line or next to it. A reference which fails any of this is reported with the content of the
	* line it points at, so the drift a code edit leaves behind can be seen and fixed. No sbt is run.
	*/
object DocRefs {
	val Usage: String =
		"""Usage: scripts/doc-refs [--loose] [<FILE.md>...]
		  |  --loose    check only that the referenced file and line exist, not what the line carries
		  |  <FILE.md>  the files to check, relative to the repository root;
		  |             by default every .md file of the repository, except the hidden and target/ directories
		  |""".stripMargin

	def main(args: Array[String]): Unit = Cli.exit(run(args.toList, Env.system()))

	private final case class Options(loose: Boolean = false, files: List[String] = Nil)

	private def parse(args: List[String], o: Options = Options()): Either[String, Options] = args match {
		case Nil => Right(o)
		case "--loose" :: rest => parse(rest, o.copy(loose = true))
		case opt :: _ if opt.startsWith("-") => Left(s"Unknown option: $opt")
		case file :: rest => parse(rest, o.copy(files = file :: o.files))
	}

	/** A reference as a doc writes it: `ActorImpl.scala:281` or `ActorSystem.scala:234, 236, 259, 261`. */
	private val Ref = """([A-Za-z0-9_]+\.scala):\s*(\d+(?:\s*,\s*\d+)*)""".r

	/** The marked-up spans of a markdown line - where a doc names the symbol a reference points at. */
	private val Span = "`([^`]+)`".r

	/** The trees searched for the referenced files. */
	private val SourceTrees = List("src/main/scala", "src/test/scala", "scripts/src")

	def run(args: List[String], env: Env): Int =
		if (args.contains("--help") || args.contains("-h")) {
			env.out.print(Usage)
			0
		} else parse(args) match {
			case Left(error) =>
				env.err.println(error)
				env.err.print(Usage)
				1
			case Right(o) => check(o, env)
		}

	private final case class Problem(where: String, message: String)

	private def check(o: Options, env: Env): Int = {
		val mdFiles =
			if (o.files.isEmpty) markdownUnder(env.root)
			else o.files.reverse.map(env.root.resolve)
		val missing = mdFiles.filterNot(Files.isRegularFile(_))
		if (missing.nonEmpty) {
			missing.foreach(f => env.err.println(s"No such file: $f"))
			1
		} else {
			val sources: Map[String, Vector[(Path, Vector[String])]] =
				SourceTrees.toVector.map(env.root.resolve).flatMap(allFilesUnder)
					.filter(_.getFileName.toString.endsWith(".scala"))
					.groupBy(_.getFileName.toString)
					.map { case (name, paths) =>
						name -> paths.map(p => (p, Files.readAllLines(p, UTF_8).asScala.toVector))
					}
			val loose = o.loose
			val perFile = mdFiles.map { md =>
				val mdLines = Files.readAllLines(md, UTF_8).asScala.toVector
				// a fenced code block is an example, not a live reference - what it holds is not checked
				val insideFence = mdLines.scanLeft(false)((fence, line) =>
					if (line.trim.startsWith("```")) !fence else fence)
				val refsOf = for {
					(mdLine, i) <- mdLines.zipWithIndex if !insideFence(i)
					ref <- Ref.findAllMatchIn(mdLine).toVector
					n <- ref.group(2).split(',').map(_.trim.toInt).toVector
				} yield checkRef(env, sources, loose, md, i + 1, mdLine, ref.group(1), n)
				(env.root.relativize(md), refsOf)
			}
			val refs = perFile.flatMap(_._2)
			val problems = refs.flatten
			val withRefs = perFile.filter(_._2.nonEmpty).map(_._1.toString).sorted.mkString(", ")
			if (problems.isEmpty) {
				if (refs.isEmpty) env.out.println("doc refs: OK | no references found")
				else env.out.println(s"doc refs: OK | ${refs.size} refs in $withRefs")
				0
			} else {
				problems.foreach(p => env.out.println(s"${p.where}: ${p.message}"))
				env.out.println(s"doc refs: FAILED | ${problems.size} of ${refs.size} refs are stale")
				1
			}
		}
	}

	/**
		* One reference: `file.scala` must exist among the candidates, line `n` must be inside it, and one
		* of the identifiers named on the doc line must appear on that line - or next to it, since a
		* reference often points into the middle of a statement and names what surrounds it - unless there
		* are no identifiers (a reference can point at a line without naming anything) or `loose` is set.
		*/
	private def checkRef(env: Env,
	                   sources: Map[String, Vector[(Path, Vector[String])]],
	                   loose: Boolean,
	                   md: Path, mdLineNumber: Int, mdLine: String,
	                   file: String, n: Int): Option[Problem] = {
		val where = s"${env.root.relativize(md)}:$mdLineNumber"
		lazy val tokens = identifiers(mdLine, file)
		sources.get(file) match {
			case None =>
				Some(Problem(where, s"$file:$n - no file named $file under ${SourceTrees.mkString(", ")}"))
			case Some(candidates) =>
				val fits = candidates.exists { case (_, lines) =>
					n <= lines.length && (loose || tokens.isEmpty || window(lines, n).exists(line => tokens.exists(t => carries(line, t))))
				}
				if (fits) None
				else {
					val inBounds = candidates.exists(_._2.length >= n)
					if (!inBounds) {
						val (path, lines) = candidates.head
						Some(Problem(where,
							s"$file:$n - line $n does not exist in ${env.root.relativize(path)} (the file has ${lines.length} lines)"))
					} else {
						val (path, lines) = candidates.collectFirst { case (p, ls) if n <= ls.length => (p, ls(n - 1)) }
							.getOrElse((candidates.head._1, ""))
						Some(Problem(where,
							s"$file:$n - none of ${tokens.mkString("[", ", ", "]")} is on line $n of ${env.root.relativize(path)} or next to it; the line reads: ${lines.trim}"))
					}
				}
		}
	}

	/** The referenced line, and one line around it on each side - a reference often points at the
		* middle of a statement and names what sits next to it.
		*/
	private def window(lines: Vector[String], n: Int): Vector[String] =
		lines.slice(math.max(n - 2, 0), math.min(n + 1, lines.length))

	/** Does `line` carry `token`, as a whole identifier and not as a substring of a longer one? */
	private def carries(line: String, token: String): Boolean =
		s"(?<![A-Za-z0-9_])${java.util.regex.Pattern.quote(token)}(?![A-Za-z0-9_])".r.findFirstIn(line).isDefined

	/**
		* The identifiers a doc line names in its marked-up spans - the candidates for what the referenced
		* line should carry. Only a span whose head is a plain (possibly dotted) identifier counts: prose
		* spans like `sbt test` name no symbol. The head ends at a bracket or a colon; the referenced
		* file's own name is left out - a reference which names nothing but the file makes no claim about
		* the content of the line, only that it exists.
		*/
	private def identifiers(mdLine: String, refFile: String): List[String] = {
		val stem = refFile.stripSuffix(".scala")
		Span.findAllMatchIn(mdLine).flatMap { m =>
			val head = m.group(1).takeWhile(c => c != '(' && c != ':').trim
			if (head.endsWith(".scala")) Nil // the span names a file, not a symbol
			else if (head.matches("[A-Za-z_][A-Za-z0-9_]*(\\.[A-Za-z_][A-Za-z0-9_]*)*") && head.length >= 3)
				head :: head.split("\\.").toList.filter(t => t.length >= 3)
			else Nil
		}.filter(t => t != refFile && t != stem).distinct.toList
	}

	/** The regular files under `dir`, recursively, skipping the hidden and target/ directories. */
	private def allFilesUnder(dir: Path): Vector[Path] = {
		if (!Files.isDirectory(dir)) Vector.empty
		else {
			val entries = Files.list(dir).iterator().asScala.toVector
			entries.filter(Files.isRegularFile(_)) ++
				entries.filter(p => Files.isDirectory(p) && !skip(p.getFileName.toString)).flatMap(allFilesUnder)
		}
	}

	private def markdownUnder(root: Path): Vector[Path] =
		allFilesUnder(root).filter(_.getFileName.toString.endsWith(".md")).sortBy(_.toString)

	private def skip(name: String): Boolean = name.startsWith(".") || name == "target"
}
