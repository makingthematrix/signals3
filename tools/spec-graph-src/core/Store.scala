package tools.core

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, LinkOption, Path}
import scala.collection.mutable
import scala.jdk.CollectionConverters.*
import scala.util.control.NonFatal

/** A spec file found in the repository: where it is, what it says, and its parsed frontmatter. */
final case class SpecFileRecord(abs: Path, rel: String, content: String, frontmatter: Frontmatter)

/**
 * The store - a port of `tools/core/store.ts` of makingthematrix.github.io.
 *
 * The index walks the repository for markdown files, skipping the directories a spec never lives
 * in, and keeps the files whose frontmatter makes them specs. Unlike the original, which caches
 * file contents by mtime and size, the scan happens once per index: the CLI is one-shot, and the
 * cache only ever served repeated scans inside one command.
 *
 * The ignored directories are the upstream list plus the build directories of this repository.
 * The walk matches them exactly, like the original; the case-folded matching is only used by the
 * path resolution of the `create` command.
 */
object Store {
  val IgnoredDirs: Set[String] = Set(
    "node_modules", ".git", "dist", "build", "_work", ".claude", ".superpowers", ".gsd",
    ".mockups", ".playwright-mcp",
    "target", ".idea", ".scala-build", "out", ".bloop", ".metals"
  )

  val SpecFileExtension = ".md"

  private def nfc(name: String): String =
    java.text.Normalizer.normalize(name, java.text.Normalizer.Form.NFC)

  /** The walk order: by NFC-folded name, then by name - the order the original sorts candidates in. */
  private[core] def compareNames(a: String, b: String): Int = {
    val folded = nfc(a).compareTo(nfc(b))
    if (folded != 0) folded else a.compareTo(b)
  }

  /** The case fold of the path resolution: NFC, then lowercase - unlike the walk's exact matching. */
  private[core] def foldName(name: String): String =
    nfc(name).toLowerCase(java.util.Locale.ROOT)

  /** Whether a name is an ignored directory under the case fold the path resolution uses. */
  private[core] def isIgnoredName(name: String): Boolean =
    IgnoredDirs.contains(foldName(name))

  /** Whether the target stays inside the root, as the original's relative-path check decides. */
  private[core] def isPathInsideRoot(root: Path, target: Path): Boolean = {
    val rel = root.relativize(target).toString
    rel != ".." && !rel.startsWith("../") && !java.nio.file.Paths.get(rel).isAbsolute
  }

  /** The entries of a directory, or None when it cannot be listed. */
  private def listDirectory(dir: Path): Option[List[String]] = {
    try {
      val stream = Files.newDirectoryStream(dir)
      try Some(stream.iterator().asScala.map(_.getFileName.toString).toList)
      finally stream.close()
    } catch {
      case NonFatal(_) => None
    }
  }

  private def isAbsolute(path: String): Boolean = {
    try java.nio.file.Paths.get(path).isAbsolute
    catch { case _: java.nio.file.InvalidPathException => false }
  }

  /** Resolves one path segment against its parent's entries, with the case fold and the ignore list. */
  private def resolvePathSegment(entries: List[String], segment: String, exists: Boolean): Either[String, String] = {
    var name = segment
    if (exists && !entries.contains(segment)) {
      val folded = foldName(segment)
      entries.filter(entry => foldName(entry) == folded) match {
        case Nil =>
          return Left(s"Path component \"$segment\" resolves to no entry its parent directory lists")
        case only :: rest if rest.nonEmpty =>
          return Left(
            s"Path component \"$segment\" matches more than one entry on this filesystem (\"${(only :: rest).mkString("\", \"")}\")"
          )
        case only :: _ => name = only
      }
    }
    if (isIgnoredName(name)) Left(s"Path is inside an ignored directory (\"$name\") and would not be indexed")
    else Right(name)
  }

  /**
   * Resolves a root-relative spec path to its canonical form: no absolute paths, no `..`, no
   * symlinks, case-folded segments matched against the directory entries, and no ignored
   * directories. Returns the root-relative path and the absolute path, or the error. The
   * Windows drive-syntax check of the original is dropped - this repository is developed on
   * POSIX systems.
   */
  def resolveSpecPath(root: Path, path: String): Either[String, (String, Path)] = {
    if (Tokenize.jsTrim(path).isEmpty) Left("Path must not be empty.")
    else if (isAbsolute(path)) Left(s"Path must be root-relative, not absolute: $path")
    else if (!path.endsWith(SpecFileExtension)) Left(s"Spec files must end in $SpecFileExtension: $path")
    else {
      try {
        val segments = java.nio.file.Paths.get(path).normalize().iterator().asScala.map(_.toString).toList
        if (segments.contains("..")) Left(s"Path must stay inside the project root: $path")
        else if (!Files.exists(root)) Left(s"Project root does not exist: $root")
        else {
          var walked = root
          var walkedExists = true
          val canonical = mutable.ListBuffer[String]()
          var error: Option[String] = None
          val iterator = segments.iterator
          while (error.isEmpty && iterator.hasNext) {
            val segment = iterator.next()
            val entries = if (walkedExists) {
              listDirectory(walked) match {
                case None =>
                  error = Some(s"Path passes through a directory the index cannot list: $path")
                  Nil
                case Some(list) => list
              }
            } else Nil
            if (error.isEmpty) {
              val exists = walkedExists && Files.exists(walked.resolve(segment), LinkOption.NOFOLLOW_LINKS)
              resolvePathSegment(entries, segment, exists) match {
                case Left(message) => error = Some(s"$message: $path")
                case Right(name) =>
                  walked = walked.resolve(name)
                  if (Files.isSymbolicLink(walked)) {
                    error = Some(s"Path passes through a symlink, which the index never follows: $path")
                  } else {
                    canonical += name
                    walkedExists = exists
                  }
              }
            }
          }
          error match {
            case Some(message) => Left(message)
            case None =>
              val rel = canonical.mkString("/")
              if (!rel.endsWith(SpecFileExtension)) Left(s"Spec files must end in $SpecFileExtension: $path")
              else if (!isPathInsideRoot(root, walked)) Left(s"Path must stay inside the project root: $path")
              else Right((rel, walked))
          }
        }
      } catch {
        case _: java.nio.file.InvalidPathException => Left(s"Invalid path: $path")
      }
    }
  }
}

/** The index of the spec files under a root. */
final class SpecIndex(val root: Path) {

  /** The spec files, in walk order. Computed once, on first use. */
  private lazy val records: List[SpecFileRecord] = scan()

  /** The graph of the spec files. Computed once, on first use. */
  lazy val graph: SpecGraph =
    Graph.buildGraph(records.map(record => SpecFileEntry(record.rel, record.frontmatter)))

  /** The record of the spec with the given id, when there is one. */
  def recordForId(id: String): Option[SpecFileRecord] =
    records.find(record => Parse.scalar(record.frontmatter, Fields.Id).contains(id))

  /** The root-relative path of the spec with the given id, when there is one. */
  def pathForId(id: String): Option[String] = recordForId(id).map(_.rel)

  /** The spec files with their full content, in walk order - what the grep and the search read. */
  def contentEntries: List[SpecContentEntry] =
    records.map(record => SpecContentEntry(record.rel, record.content, record.frontmatter))

  /** The absolute path of a root-relative path. */
  def absPath(rel: String): Path = root.resolve(rel)

  /** All markdown files under the root, depth-first, each directory's children in walk order. */
  private def walk(dir: Path): List[Path] = {
    val found =
      try {
        val stream = Files.newDirectoryStream(dir)
        try stream.iterator.asScala.toList
        finally stream.close()
      } catch {
        case NonFatal(_) => Nil // a directory the index cannot list yields nothing, as in the original
      }
    val candidates = found.flatMap { path =>
      val name = path.getFileName.toString
      if (Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) {
        if (Store.IgnoredDirs.contains(name)) None else Some((name, true, path))
      } else if (Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) && name.endsWith(Store.SpecFileExtension)) {
        Some((name, false, path))
      } else None // symlinks are neither followed nor indexed, as in the original
    }
    candidates
      .sortWith((a, b) => Store.compareNames(a._1, b._1) < 0)
      .flatMap { case (_, isDirectory, path) => if (isDirectory) walk(path) else List(path) }
  }

  /** The spec files under the root: readable markdown files whose frontmatter carries an id and a type. */
  private def scan(): List[SpecFileRecord] = {
    walk(root).flatMap { abs =>
      try {
        // new String(bytes, UTF_8) replaces malformed input, like the original's utf8 read
        val content = new String(Files.readAllBytes(abs), StandardCharsets.UTF_8)
        val parsed = Parse.parseFile(content)
        if (Parse.isSpec(parsed.frontmatter)) {
          val rel = root.relativize(abs).iterator().asScala.mkString("/")
          Some(SpecFileRecord(abs, rel, content, parsed.frontmatter.get))
        } else None
      } catch {
        case NonFatal(_) => None // an unreadable file is skipped, as in the original
      }
    }
  }
}
