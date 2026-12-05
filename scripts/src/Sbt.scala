package scripts

import java.io.{ByteArrayOutputStream, IOException}
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.Path
import java.util.concurrent.TimeUnit

/**
	* The outcome of one sbt run.
	*
	* @param output   everything sbt printed (the standard output and error together), normalized -
	*                 see [[Sbt.normalize]]
	* @param exit     the exit code of sbt; `None` if it did not finish: it timed out or did not start
	* @param timedOut sbt was killed because it ran longer than `limitSec`
	*/
final case class SbtResult(output: String, exit: Option[Int], timedOut: Boolean = false, limitSec: Long = 0) {
	val lines: Vector[String] = output.linesIterator.toVector

	/** The lines sbt logged at the error level. */
	def errorLines: Vector[String] = lines.filter(_.startsWith("[error]"))

	/**
		* sbt failed: by its exit code or - as a second witness - by an error in its log. Both are
		* looked at because each has let a failure through before: the log alone when the judgement was
		* a `grep` in a pipeline, the exit code alone would when sbt is wrapped by something which eats it.
		*/
	def failed: Boolean = !exit.contains(0) || errorLines.nonEmpty
}

trait Sbt {
	def run(task: String): SbtResult
}

object Sbt {
	/** The limit of one sbt run, in seconds, when `SCRIPTS_SBT_TIMEOUT` does not say otherwise. */
	val DefaultTimeoutSec = 280L
	val TimeoutVar = "SCRIPTS_SBT_TIMEOUT"

	/**
		* The flags of every sbt run. They normalize the output at the source: `noformat` stops the ANSI
		* painting, `supershell` stops the interactive progress layer - both can corrupt an output which
		* is not read by a human in a terminal - and `-batch` stops sbt from asking questions.
		*/
	val Flags: List[String] = List("-Dsbt.log.noformat=true", "-Dsbt.supershell=false", "-batch")

	def timeoutFromEnv(): Long =
		sys.env.get(TimeoutVar).flatMap(_.trim.toLongOption).filter(_ > 0).getOrElse(DefaultTimeoutSec)

	private val Ansi = "\u001b\\[[0-9;]*[A-Za-z]".r

	/**
		* Makes an sbt output safe to read line by line: the ANSI escape sequences are removed (munit
		* paints its report even when sbt is told not to), and a carriage return - which a progress line
		* uses to overwrite itself - becomes a line break, so what follows it starts a line of its own.
		*/
	def normalize(raw: String): String = Ansi.replaceAllIn(raw, "").replace("\r\n", "\n").replace('\r', '\n')
}

/**
	* The real sbt, started in the root of the repository.
	*
	* @param command the program to run - `sbt` from the `PATH`; the self-test puts a fake one there
	*/
final class RealSbt(root: Path, timeoutSec: Long, command: String = "sbt") extends Sbt {
	override def run(task: String): SbtResult = {
		val pb = new ProcessBuilder((command :: Sbt.Flags ::: List(task))*)
		pb.directory(root.toFile)
		pb.redirectErrorStream(true)
		try {
			val p = pb.start()
			p.getOutputStream.close() // sbt gets no input: a batch run must not wait for any
			val buf = new ByteArrayOutputStream()
			val reader = new Thread(() => {
				try p.getInputStream.transferTo(buf) catch {
					case _: IOException => // the stream was closed under us when sbt was killed
				}
				()
			})
			reader.setDaemon(true)
			reader.start()

			val finished = p.waitFor(timeoutSec, TimeUnit.SECONDS)
			if (!finished) {
				// sbt is a launcher script with a JVM below it, and that one forks more: all of them go
				p.descendants().forEach { h => h.destroyForcibly(); () }
				p.destroyForcibly()
				p.waitFor()
			}
			reader.join(5000)
			val output = Sbt.normalize(buf.toString(UTF_8))
			if (finished) SbtResult(output, Some(p.exitValue()))
			else SbtResult(output, None, timedOut = true, limitSec = timeoutSec)
		} catch {
			case e: IOException => SbtResult(s"[error] could not start $command: ${e.getMessage}\n", None)
		}
	}
}
