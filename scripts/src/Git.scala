package scripts

import java.io.IOException
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.Path

/**
	* Runs git for the scripts: in the given directory (or the current one), with the standard output
	* and error merged into `out` - or, with `inherit`, passed straight to the terminal, for the git
	* commands a person should see and answer. A command which cannot even start exits 127, with the
	* reason in `out`.
	*/
object Git {
	final case class Result(exit: Int, out: String) {
		def lines: List[String] = out.linesIterator.toList
	}

	def run(args: List[String], cwd: Option[Path] = None, inherit: Boolean = false): Result =
		try {
			val pb = new ProcessBuilder(("git" :: args)*)
			cwd.foreach(dir => pb.directory(dir.toFile))
			if (inherit) pb.inheritIO() else pb.redirectErrorStream(true)
			val p = pb.start()
			val out = if (inherit) "" else new String(p.getInputStream.readAllBytes(), UTF_8)
			Result(p.waitFor(), out)
		} catch {
			case e: IOException => Result(127, s"could not start git: ${e.getMessage}")
		}
}
