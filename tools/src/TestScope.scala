package scripts

import java.nio.file.{Files, Path}
import scala.jdk.CollectionConverters.*

/**
	* `tools/test-scope` - maps the changed files to the test suites which cover them, so a test run
	* can be scoped to what the change can break instead of running the full suite. No sbt is run.
	*
	* The mapping is name-based: a main source `Foo.scala` is covered by `FooSpec.scala` in the same
	* package when that spec exists, and by the whole package (`pkg.*`) when it does not - the package
	* pattern subsumes any more specific spec of the same package. A changed test file runs its own
	* spec. A change outside the source trees (build.sbt, tools/) cannot be scoped and suggests
	* the full suite.
	*/
object TestScope {
	val Usage: String =
		"""Usage: tools/test-scope [--seq] [--all] [<file>...]
		  |  (no files)   use `git diff --name-only HEAD` to find the changed files
		  |  <file>       the changed files, relative to the repository root
		  |  --seq        add --seq to the printed testsuite command
		  |  --all        also print the full-suite command for comparison
		  |""".stripMargin

	def main(args: Array[String]): Unit = Cli.exit(run(args.toList, Env.system()))

	private final case class Options(seq: Boolean = false, all: Boolean = false, files: List[String] = Nil)

	private def parse(args: List[String], o: Options = Options()): Either[String, Options] = args match {
		case Nil => Right(o)
		case "--seq" :: rest => parse(rest, o.copy(seq = true))
		case "--all" :: rest => parse(rest, o.copy(all = true))
		case opt :: _ if opt.startsWith("-") => Left(s"Unknown option: $opt")
		case file :: rest => parse(rest, o.copy(files = file :: o.files))
	}

	/** A test scope: either one spec or a whole package pattern. */
	private enum Scope {
		case Spec(name: String)
		case Package(pattern: String)

		def render: String = this match {
			case Spec(name) => name
			case Package(pattern) => pattern
		}
	}

	def run(args: List[String], env: Env): Int =
		if (args.contains("--help") || args.contains("-h")) {
			env.out.print(Usage)
			0
		} else parse(args) match {
			case Left(error) =>
				env.err.println(error)
				env.err.print(Usage)
				1
			case Right(o) =>
				val files = if (o.files.nonEmpty) o.files.reverse else gitChangedFiles(env)
				if (files.isEmpty) {
					env.out.println("No changed files.")
					0
				} else {
					val (scopes, unscoped) = scope(files, env)
					report(files, scopes, unscoped, o, env)
				}
		}

	/** The changed files according to git, relative to the repository root. */
	private def gitChangedFiles(env: Env): List[String] = {
		val res = Git.run(List("diff", "--name-only", "HEAD"), cwd = Some(env.root))
		if (res.exit != 0) {
			env.err.println(s"git diff failed: ${res.out.trim}")
			Nil
		} else res.lines.filter(_.nonEmpty)
	}

	/**
		* Maps every changed file to its test scope and merges them: a package pattern subsumes the
		* individual specs of that package. Returns the merged scopes and the files which could not
		* be scoped (changes outside the source trees).
		*/
	private def scope(files: List[String], env: Env): (List[Scope], List[String]) = {
		val mainRoot = env.root.resolve("src/main/scala")
		val testRoot = env.root.resolve("src/test/scala")
		// index the existing specs by their fully qualified name
		val specs: Set[String] =
			if (!Files.isDirectory(testRoot)) Set.empty
			else allFilesUnder(testRoot)
				.filter(_.getFileName.toString.endsWith("Spec.scala"))
				.map(p => className(testRoot, p))
				.toSet

		val (unscoped, scoped) = files.partitionMap { file =>
			val path = env.root.resolve(file)
			if (file.startsWith("src/main/scala/") && file.endsWith(".scala")) {
				val pkg = packageOf(mainRoot, path)
				val name = path.getFileName.toString.stripSuffix(".scala")
				val specName = if (pkg.isEmpty) s"${name}Spec" else s"$pkg.${name}Spec"
				if (specs.contains(specName)) Right(Scope.Spec(specName))
				else Right(Scope.Package(if (pkg.isEmpty) "*" else s"$pkg.*"))
			} else if (file.startsWith("src/test/scala/") && file.endsWith("Spec.scala")) {
				Right(Scope.Spec(className(testRoot, path)))
			} else if (file.startsWith("src/test/scala/") && file.endsWith(".scala")) {
				// a non-spec test file (a helper, a fixture): its package's specs cover it
				val pkg = packageOf(testRoot, path)
				Right(Scope.Package(if (pkg.isEmpty) "*" else s"$pkg.*"))
			} else {
				Left(file)
			}
		}

		// merge: a package pattern subsumes the specs of the same package
		val merged = scoped.foldLeft(List.empty[Scope]) { (acc, s) =>
			if (acc.exists(existing => subsumes(existing, s))) acc
			else s :: acc.filterNot(existing => subsumes(s, existing))
		}
		(merged.reverse, unscoped)
	}

	/** Does scope `a` already cover scope `b`? A package covers its specs. */
	private def subsumes(a: Scope, b: Scope): Boolean = (a, b) match {
		case (Scope.Package(pa), Scope.Package(pb)) => pa == pb
		case (Scope.Package(pa), Scope.Spec(sb)) =>
			val prefix = pa.stripSuffix(".*")
			prefix.isEmpty || sb.startsWith(prefix + ".")
		case (Scope.Spec(sa), Scope.Spec(sb)) => sa == sb
		case (Scope.Spec(_), Scope.Package(_)) => false
	}

	private def report(files: List[String], scopes: List[Scope], unscoped: List[String], o: Options, env: Env): Int = {
		env.out.println(s"Changed files (${files.size}):")
		files.foreach(f => env.out.println(s"  $f"))
		env.out.println()

		if (unscoped.nonEmpty) {
			env.out.println("Cannot be scoped to a suite (run the full suite):")
			unscoped.foreach(f => env.out.println(s"  $f"))
			env.out.println()
		}

		val seq = if (o.seq) " --seq" else ""
		if (scopes.isEmpty && unscoped.nonEmpty) {
			env.out.println("Run:")
			env.out.println(s"  tools/testsuite --all$seq")
		} else if (scopes.nonEmpty) {
			val distinct = scopes.distinctBy(_.render)
			env.out.println("Test scopes:")
			distinct.foreach(s => env.out.println(s"  ${s.render}"))
			env.out.println()
			env.out.println("Run:")
			if (unscoped.nonEmpty) {
				env.out.println(s"  tools/testsuite --all$seq")
			} else {
				val args = distinct.map(s => s"'${s.render}'").mkString(" ")
				env.out.println(s"  tools/testsuite $args$seq")
				if (o.all) {
					env.out.println(s"  # or the full suite:")
					env.out.println(s"  tools/testsuite --all$seq")
				}
			}
		}
		0
	}

	/** The fully qualified class name of a source file under `root` (without the .scala extension). */
	private def className(root: Path, file: Path): String = {
		val rel = root.relativize(file).toString.stripSuffix(".scala")
		rel.replace('/', '.').replace('\\', '.')
	}

	/** The package of a source file under `root`, as a dotted string. */
	private def packageOf(root: Path, file: Path): String = {
		val parent = file.getParent
		if (parent == null || parent == root) ""
		else root.relativize(parent).toString.replace('/', '.').replace('\\', '.')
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

	private def skip(name: String): Boolean = name.startsWith(".") || name == "target"
}
