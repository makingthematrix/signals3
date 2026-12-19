package tools

import java.io.PrintStream
import java.nio.file.Path

/**
 * What a tool works with: the repository root it defaults to and the streams it prints to.
 * The tools take all of it from here, so the tests can call them with a repository of their own
 * and captured streams. `--root` on the command line overrides the root for one run.
 */
final class Env(val root: Path, val out: PrintStream, val err: PrintStream)

object Env {

  /**
   * The environment of a tool started from the command line. The default root is the current
   * directory, like the TypeScript tool this ports.
   */
  def system(): Env = new Env(Path.of("").toAbsolutePath.normalize, System.out, System.err)
}

object Cli {

  /** Ends the tool with the given exit code - after everything printed so far is out. */
  def exit(code: Int): Nothing = {
    System.out.flush()
    System.err.flush()
    sys.exit(code)
  }
}
