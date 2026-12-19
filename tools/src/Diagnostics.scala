package scripts

/** A diagnostic of the compiler, as its header line in the sbt output announces it. */
final case class Diagnostic(isError: Boolean, file: String, line: Int, column: Int, code: Option[String], title: String)

object Diagnostics {
	// The header line of a diagnostic, as the Scala 3 compiler renders it:
	//   [error] -- [E008] Not Found Error: /path/File.scala:5:4
	//   [warn] -- Feature Warning: /path/File.scala:280:10
	//   -- Error: /path/File.scala:1:2 ------------
	// The code in brackets and the title before the kind are both optional - a warning without a code
	// is a warning all the same. The match is anchored to the start of the line (after the level tag
	// sbt puts there) so that the text of an explanation can't pass for a header.
	private val Header =
		"""^(?:\[[a-z]+\] )?-- (?:\[(E\d+)\] )?(?:(.*?) )?(Error|Warning): (.+):(\d+):(\d+)[ -]*$""".r

	def parse(line: String): Option[Diagnostic] = line match {
		case Header(code, title, kind, file, row, column) =>
			Some(Diagnostic(kind == "Error", file, row.toInt, column.toInt, Option(code), Option(title).getOrElse("")))
		case _ => None
	}

	def all(lines: Iterable[String]): List[Diagnostic] = lines.iterator.flatMap(parse).toList

	private val PrimaryLine = """(?:\[error\] )?\s*\d*\s*\|(?!-{3,}).*""".r

	/** The first error as rendered by the compiler: header, source excerpt, and message, without the `-explain` appendix. */
	def firstError(lines: Vector[String]): Vector[String] = {
		val fromError = lines.iterator.dropWhile(line => !parse(line).exists(_.isError))
		fromError.nextOption().fold(Vector.empty[String]) { header =>
			header +: fromError.takeWhile(PrimaryLine.matches).toVector
		}
	}

	/** How many diagnostics each file has - most first, and by name among equals. */
	def perFile(diagnostics: List[Diagnostic]): List[(String, Int)] =
		diagnostics.groupMapReduce(_.file)(_ => 1)(_ + _).toList.sortBy((file, count) => (-count, file))

	/** The per-file table as the scripts print it: the count, right-aligned, and the file. */
	def table(diagnostics: List[Diagnostic]): List[String] =
		perFile(diagnostics).map((file, count) => f"$count%4d $file")
}

object Lines {
	/**
		* The lines which `grep -A<after>` prints: every line the predicate picks and `after` lines
		* following it, in order, with a `--` between the blocks which do not touch.
		*/
	def withContext(lines: Vector[String], after: Int)(pick: String => Boolean): Vector[String] = {
		val wanted = lines.indices.filter(i => pick(lines(i))).flatMap(i => i to math.min(i + after, lines.size - 1)).distinct.sorted
		val out = Vector.newBuilder[String]
		var last = -2
		wanted.foreach { i =>
			if (last >= 0 && i != last + 1) out += "--"
			out += lines(i)
			last = i
		}
		out.result()
	}
}
