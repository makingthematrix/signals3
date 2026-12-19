package scripts.selftest

import java.io.{ByteArrayOutputStream, IOException}
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.Path
import java.util.concurrent.TimeUnit

/**
	* Runs an external command for the self-test: the standard output and the standard error are merged
	* (like `2>&1`), the given text is fed to the standard input, and a command which does not finish
	* in time is killed together with its descendants.
	*/
object Proc {
	final case class Result(exit: Int, out: String, millis: Long, timedOut: Boolean) {
		def lines: List[String] = out.linesIterator.toList
	}

	def run(cmd: Seq[String],
	        cwd: Path,
	        env: Map[String, String] = Map.empty,
	        stdin: String = "",
	        timeoutSec: Long = 900,
	        unsetEnv: Set[String] = Set.empty): Result = {
		val pb = new ProcessBuilder(cmd*)
		pb.directory(cwd.toFile)
		pb.redirectErrorStream(true)
		env.foreach { (k, v) => pb.environment().put(k, v) }
		unsetEnv.foreach(k => pb.environment().remove(k))

		val start = System.nanoTime()
		val p = pb.start()
		val buf = new ByteArrayOutputStream()
		val writer = new Thread(() => {
			try {
				val os = p.getOutputStream
				os.write(stdin.getBytes(UTF_8))
				os.close()
			} catch {
				case _: IOException => // the command did not read its input - fine
			}
			()
		})
		val reader = new Thread(() => {
			try p.getInputStream.transferTo(buf) catch {
				case _: IOException => // the stream was closed under us when the command was killed
			}
			()
		})
		writer.start()
		reader.start()

		val finished = p.waitFor(timeoutSec, TimeUnit.SECONDS)
		if (!finished) {
			p.descendants().forEach { h => h.destroyForcibly(); () }
			p.destroyForcibly()
			p.waitFor()
		}
		reader.join(5000)
		val out = buf.synchronized { buf.toString(UTF_8) }
		Result(if (finished) p.exitValue() else -1, out, (System.nanoTime() - start) / 1000000L, !finished)
	}
}
