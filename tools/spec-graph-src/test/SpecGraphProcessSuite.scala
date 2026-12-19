package tools

import java.io.InputStream
import java.nio.charset.StandardCharsets
import java.nio.file.{Files, LinkOption, Path}
import java.util.concurrent.TimeUnit
import scala.concurrent.duration.{Duration, DurationInt}
import scala.concurrent.{Await, ExecutionContext, Future}
import scala.jdk.CollectionConverters.*

/** Smoke tests of the real `tools/spec-graph` launcher, its streams, and its process exit codes. */
class SpecGraphProcessSuite extends munit.FunSuite {

  private val ProcessTimeoutSeconds = 60L

  override def munitTimeout: Duration = 3.minutes

  private def repositoryRoot(): Option[Path] = {
    def loop(directory: Path): Option[Path] =
      if (Files.isRegularFile(directory.resolve("tools/spec-graph"))) Some(directory)
      else Option(directory.getParent).flatMap(loop)

    loop(Path.of("").toAbsolutePath.normalize)
  }

  private def repoRoot(): Path =
    repositoryRoot().getOrElse(fail("Cannot find tools/spec-graph above the working directory."))

  private def readFully(stream: InputStream): String =
    try new String(stream.readAllBytes(), StandardCharsets.UTF_8)
    finally stream.close()

  private def destroyProcessTree(process: Process): Unit = {
    val descendants = process.descendants()
    try descendants.forEach(handle => { handle.destroyForcibly(); () })
    finally descendants.close()
    process.destroyForcibly()
    ()
  }

  private final case class ProcessResult(status: Int, stdout: String, stderr: String)

  private def runLauncher(arguments: List[String], cwd: Path): ProcessResult = {
    val command = repoRoot().resolve("tools/spec-graph").toString :: arguments
    val process = new ProcessBuilder(command.asJava).directory(cwd.toFile).start()
    val stdout = Future(readFully(process.getInputStream))(using ExecutionContext.global)
    val stderr = Future(readFully(process.getErrorStream))(using ExecutionContext.global)
    val finished =
      try process.waitFor(ProcessTimeoutSeconds, TimeUnit.SECONDS)
      catch {
        case error: InterruptedException =>
          destroyProcessTree(process)
          Thread.currentThread().interrupt()
          throw error
      }
    if (!finished) {
      destroyProcessTree(process)
      process.waitFor()
      fail(s"tools/spec-graph timed out after $ProcessTimeoutSeconds seconds: ${arguments.mkString(" ")}")
    }
    ProcessResult(
      process.exitValue(),
      Await.result(stdout, 5.seconds),
      Await.result(stderr, 5.seconds)
    )
  }

  private def deleteRecursively(path: Path): Unit = {
    if (Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) {
      val stream = Files.newDirectoryStream(path)
      try stream.iterator().asScala.foreach(deleteRecursively)
      finally stream.close()
    }
    Files.deleteIfExists(path)
    ()
  }

  test("the real launcher prints help with exit 0 and rejects a bogus command with exit 1") {
    val root = repoRoot()
    val help = runLauncher(List("help"), root)
    assertEquals(help.status, 0, help.stderr)
    assert(help.stdout.contains("Usage: tools/spec-graph"), help.stdout)

    val bogus = runLauncher(List("bogus"), root)
    assertEquals(bogus.status, 1, bogus.stdout + bogus.stderr)
    assert(bogus.stderr.contains("Error: Unknown command \"bogus\"."), bogus.stderr)
  }

  test("the real launcher creates and gets a spec in a disposable root") {
    val root = Files.createTempDirectory("spec-graph-process-")
    try {
      val create = runLauncher(
        List(
          "--root", root.toString,
          "create", "cache/SPEC.md",
          "--id", "process-cache",
          "--type", "module-design",
          "--title", "Process cache"
        ),
        repoRoot()
      )
      assertEquals(create.status, 0, create.stderr)
      assert(create.stdout.contains("Created cache/SPEC.md (id: process-cache)."), create.stdout)
      assert(Files.isRegularFile(root.resolve("cache/SPEC.md")))

      val get = runLauncher(List("--root", root.toString, "get", "process-cache"), repoRoot())
      assertEquals(get.status, 0, get.stderr)
      assert(get.stdout.contains("process-cache [module-design]"), get.stdout)
      assert(get.stdout.contains("path: cache/SPEC.md"), get.stdout)
    } finally deleteRecursively(root)
  }
}
