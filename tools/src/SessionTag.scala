package scripts

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path}
import scala.jdk.CollectionConverters.*

/**
	* `tools/session-tag` - reads, checks, and writes the vibe session hashtag at the top of a task
	* document. The hashtag is the session ID used in `vibe --continue <hashtag>`; it sits in an HTML
	* comment on the first line of the document, like `<!-- vibe-session: <id> -->`.
	*
	* The session continuity rule (AGENTS.md): when picking up a task, the stored hashtag must match
	* the current session ID. On a mismatch the agent stops and asks the user whether to update it.
	* This tool makes that check one command instead of a manual read-and-compare.
	*
	* Subcommands:
	*   show  <FILE.md>            print the stored hashtag (exit 0) or report none (exit 2)
	*   check <FILE.md> [ID]       compare the stored hashtag with the current (or given) session ID;
	*                              exit 0 on match, 1 on mismatch, 2 when the file has no hashtag
	*   set   <FILE.md> [ID]       write the current (or given) session ID as the hashtag, replacing
	*                              an existing one or inserting a new first line
	*
	* The current session ID is detected by finding the most recently modified meta.json under
	* ~/.vibe/logs/session/unified/ whose origin_directory matches the working directory. An explicit
	* ID argument always wins.
	*/
object SessionTag {
	val Usage: String =
		"""Usage: tools/session-tag <command> <FILE.md> [SESSION_ID]
		  |  show  <FILE.md>         print the stored vibe session hashtag
		  |  check <FILE.md> [ID]    compare the stored hashtag with the current (or given) session ID
		  |  set   <FILE.md> [ID]    write the current (or given) session ID as the hashtag
		  |
		  |The hashtag is an HTML comment on the first line: <!-- vibe-session: <id> -->
		  |Without [ID], the current session is detected from ~/.vibe/logs/session/unified/.
		  |Exit codes: 0 = match / success, 1 = mismatch, 2 = no hashtag / usage error.
		  |""".stripMargin

	/** The HTML comment marker that carries the hashtag. */
	private val Marker = "vibe-session:"

	private val Comment = """<!--\s*vibe-session:\s*(\S+)\s*-->""".r

	def main(args: Array[String]): Unit = Cli.exit(run(args.toList, Env.system()))

	def run(args: List[String], env: Env): Int =
		if (args.contains("--help") || args.contains("-h")) {
			env.out.print(Usage)
			0
		} else args match {
			case command :: file :: rest =>
				val path = env.root.resolve(file)
				if (!Files.isRegularFile(path)) {
					env.err.println(s"No such file: $file")
					2
				} else command match {
					case "show"  => show(path, env)
					case "check" => check(path, rest.headOption, env)
					case "set"   => set(path, rest.headOption, env)
					case other =>
						env.err.println(s"Unknown command: $other")
						env.err.print(Usage)
						2
				}
			case _ =>
				env.err.print(Usage)
				2
		}

	/** Reads the stored hashtag from the first line of the file, if present. */
	private def readTag(path: Path): Option[String] =
		Files.readAllLines(path, UTF_8).asScala.headOption.flatMap { line =>
			Comment.findFirstMatchIn(line).map(_.group(1))
		}

	private def show(path: Path, env: Env): Int =
		readTag(path) match {
			case Some(id) =>
				env.out.println(id)
				0
			case None =>
				env.err.println(s"No vibe-session hashtag found in ${env.root.relativize(path)}")
				2
		}

	private def check(path: Path, idArg: Option[String], env: Env): Int =
		readTag(path) match {
			case None =>
				env.err.println(s"No vibe-session hashtag found in ${env.root.relativize(path)}")
				2
			case Some(stored) =>
				resolveSessionId(idArg, env) match {
					case Left(error) =>
						env.err.println(error)
						2
					case Right(current) =>
						if (stored == current) {
							env.out.println(s"OK: session $current matches the stored hashtag")
							0
						} else {
							env.out.println(s"MISMATCH: stored hashtag is $stored, current session is $current")
							env.out.println("Stop and ask the user whether the stored hashtag should be updated.")
							1
						}
				}
		}

	private def set(path: Path, idArg: Option[String], env: Env): Int =
		resolveSessionId(idArg, env) match {
			case Left(error) =>
				env.err.println(error)
				2
			case Right(id) =>
				val lines = Files.readAllLines(path, UTF_8).asScala.toVector
				val newLine = s"<!-- $Marker $id -->"
				val updated =
					if (lines.nonEmpty && Comment.findFirstIn(lines.head).isDefined) newLine +: lines.tail
					else newLine +: lines
				Files.write(path, updated.asJava, UTF_8)
				env.out.println(s"Set vibe-session hashtag to $id in ${env.root.relativize(path)}")
				0
		}

	/**
		* Resolves the session ID: the explicit argument if given, otherwise the most recently modified
		* session under ~/.vibe/logs/session/unified/ whose origin_directory matches the working
		* directory. Returns Left with an error message when no session can be determined.
		*/
	private def resolveSessionId(idArg: Option[String], env: Env): Either[String, String] =
		idArg match {
			case Some(id) => Right(id)
			case None     => detectSessionId(env)
		}

	private def detectSessionId(env: Env): Either[String, String] = {
		val vibeHome = sys.env.get("VIBE_HOME").filter(_.nonEmpty)
			.map(Path.of(_))
			.getOrElse(Path.of(sys.props("user.home"), ".vibe"))
		val unified = vibeHome.resolve("logs/session/unified")
		if (!Files.isDirectory(unified)) {
			Left(s"No vibe session directory at $unified - pass the session ID explicitly")
		} else {
			val cwd = env.root.toRealPath().toString
			val candidates = Files.list(unified).iterator().asScala
				.filter(p => Files.isDirectory(p) && !p.getFileName.toString.startsWith("."))
				.flatMap { dir =>
					val meta = dir.resolve("meta.json")
					if (!Files.isRegularFile(meta)) None
					else {
						val content = Files.readString(meta, UTF_8)
						val origin = """"origin_directory"\s*:\s*"([^"]+)"""".r.findFirstMatchIn(content).map(_.group(1))
						origin.filter(_ == cwd).map { _ =>
							val mtime = Files.getLastModifiedTime(meta).toMillis
							val id = dir.getFileName.toString
							(mtime, id)
						}
					}
				}
				.toVector
			if (candidates.isEmpty) {
				Left(s"No vibe session found for $cwd - pass the session ID explicitly")
			} else {
				Right(candidates.maxBy(_._1)._2)
			}
		}
	}
}
