package scripts

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.Files

/**
	* `scripts/mk-smoke` - scaffolds a temporary smoke-test main object: a quick executable check for
	* when the test suite can't run (e.g. in the middle of a refactoring) or when a change is easier to
	* verify through a tiny main than through a spec. The scaffold bakes in the lessons of this project:
	*  - braces syntax only (tabs break the colon syntax of Scala 3),
	*  - the PASS/FAIL/SMOKE harness with a `waitFor` deadline loop,
	*  - the right imports for the chosen package,
	*  - for actors: query actors BEFORE closing them (an ask on a closed actor just fails), and mind
	*    the erased type parameters of the `SystemMsg` cases.
	*/
object MkSmoke {
	val Usage: String =
		"""Usage: scripts/mk-smoke <Name> [main|actors|priv|stress]
		  |  main     package io.github.makingthematrix.signals3          (the default)
		  |  actors   package io.github.makingthematrix.signals3.actors   (an actor model smoke)
		  |  priv     package io.github.makingthematrix.signals3.priv     (access to the priv classes)
		  |  stress   the threads skeleton for concurrency verification: N mutating threads and
		  |           M reading threads, every exception collected, the final state checked after
		  |           all the threads join
		  |""".stripMargin

	/** A kind of smoke: the package its object goes to and the text of the object. */
	final case class Flavor(name: String, pkg: String, template: String)

	private val ObjectName = "[A-Za-z_][A-Za-z0-9_]*".r

	def main(args: Array[String]): Unit = Cli.exit(run(args.toList, Env.system()))

	def run(args: List[String], env: Env): Int = args match {
		case _ if args.contains("--help") || args.contains("-h") =>
			env.out.print(Usage)
			0
		case name :: rest if rest.sizeIs <= 1 && !name.startsWith("-") =>
			val flavorName = rest.headOption.getOrElse("main")
			Flavors.find(_.name == flavorName) match {
				case None =>
					env.err.println(s"Unknown flavor: $flavorName (use main, actors, priv, or stress)")
					1
				case Some(_) if !ObjectName.matches(name) =>
					env.err.println(s"Not a name of a Scala object: $name")
					1
				case Some(flavor) => create(name, flavor, env)
			}
		case _ =>
			env.err.print(Usage)
			1
	}

	private def create(name: String, flavor: Flavor, env: Env): Int = {
		val dir = env.mainSources.resolve(flavor.pkg.replace('.', '/'))
		val file = dir.resolve(s"$name.scala")
		if (Files.exists(file)) {
			env.err.println(s"$file already exists - pick another name")
			1
		} else {
			Files.createDirectories(dir)
			Files.writeString(file, render(name, flavor), UTF_8)
			env.out.println(s"created: $file")
			env.out.println(s"edit it, then run: scripts/smoke $name   (add -k to keep the file)")
			0
		}
	}

	def render(name: String, flavor: Flavor): String =
		flavor.template.replace("@NAME@", name).replace("@PKG@", flavor.pkg)

	// ------------------------------------------------------------------ the templates
	// The parts shared by the flavors. They are plain strings with @NAME@ and @PKG@ placeholders, and
	// they are indented with tabs - like the sources of the library.

	private val CheckHarness =
		"""	var failures = List.empty[String]
		  |	def check(name: String)(cond: Boolean): Unit =
		  |		if (cond) println("PASS " + name) else { failures ::= name; println("FAIL " + name) }
		  |""".stripMargin

	private val WaitFor =
		"""	def waitFor(cond: => Boolean, ms: Long = 5000): Boolean = {
		  |		val start = System.currentTimeMillis()
		  |		while (!cond) {
		  |			if (System.currentTimeMillis() - start > ms) return false
		  |			Thread.sleep(10)
		  |		}
		  |		true
		  |	}
		  |""".stripMargin

	private val Verdict =
		"""		if (failures.nonEmpty) println("SMOKE FAILED: " + failures.reverse.mkString(", "))
		  |		else println("SMOKE OK")
		  |	}
		  |}
		  |""".stripMargin

	private val GlobalContext =
		"""	implicit val ec: ExecutionContext = ExecutionContext.global
		  |""".stripMargin

	private val Main = Flavor("main", Env.MainPackage,
		"""package @PKG@
		  |
		  |import io.github.makingthematrix.signals3.Behaviors
		  |
		  |import scala.concurrent.ExecutionContext
		  |
		  |/** TEMPORARY smoke test - run with scripts/smoke, which deletes this file afterwards. */
		  |object @NAME@ {
		  |""".stripMargin + GlobalContext + "\n" + CheckHarness + "\n" + WaitFor + "\n" +
		"""	def main(args: Array[String]): Unit = {
		  |		// TODO: the checks of the smoke
		  |
		  |""".stripMargin + Verdict)

	private val Actors = Flavor("actors", s"${Env.MainPackage}.actors",
		"""package @PKG@
		  |
		  |import io.github.makingthematrix.signals3.Behaviors
		  |import io.github.makingthematrix.signals3.actors.SystemMsg.*
		  |
		  |import scala.concurrent.ExecutionContext
		  |import scala.concurrent.duration.*
		  |
		  |/** TEMPORARY smoke test - run with scripts/smoke, which deletes this file afterwards. */
		  |object @NAME@ {
		  |""".stripMargin + GlobalContext + "\n" + CheckHarness + "\n" + WaitFor + "\n" +
		"""	def main(args: Array[String]): Unit = {
		  |		// NOTE: query actors BEFORE closing them - ask on a closed actor fails
		  |		// with ActorIsClosed. The type parameters of SystemMsg cases (e.g. Ref)
		  |		// are erased at runtime - cast the payloads where needed.
		  |
		  |		// TODO: the checks of the smoke
		  |
		  |""".stripMargin + Verdict)

	private val Priv = Flavor("priv", s"${Env.MainPackage}.priv",
		"""package @PKG@
		  |
		  |import io.github.makingthematrix.signals3.Behaviors
		  |
		  |import scala.concurrent.ExecutionContext
		  |
		  |/** TEMPORARY smoke test in the priv package - run with scripts/smoke, which
		  |  * deletes this file afterwards. This is the way to test priv classes like
		  |  * BehaviorRegistry directly.
		  |  */
		  |object @NAME@ {
		  |""".stripMargin + GlobalContext + "\n" + CheckHarness + "\n" +
		"""	def main(args: Array[String]): Unit = {
		  |		// TODO: the checks of the smoke
		  |
		  |""".stripMargin + Verdict)

	private val Stress = Flavor("stress", Env.MainPackage,
		"""package @PKG@
		  |
		  |/** TEMPORARY stress smoke - run with scripts/smoke, which deletes this file afterwards.
		  |  * The skeleton for concurrency verification: mutating threads + reading threads,
		  |  * every exception collected, the final state checked only after all threads join.
		  |  * The lessons baked in below:
		  |  *  - a Thread lambda must end with `()` - a body returning a value is not a Runnable,
		  |  *  - build the thread list with explicit parens: `adders ++ (extra +: runners)`,
		  |  *  - ConcurrentHashMap-backed sets and maps have no iteration order - never assert on it,
		  |  *  - Try.apply rethrows fatals - catch OutOfMemoryError and friends by hand.
		  |  */
		  |object @NAME@ {
		  |""".stripMargin + CheckHarness + "\n" +
		"""	def main(args: Array[String]): Unit = {
		  |		val errors = java.util.Collections.synchronizedList(new java.util.ArrayList[String]())
		  |
		  |		val workers = (1 to 4).map { _ =>
		  |			new Thread(() => {
		  |				try {
		  |					// TODO: the mutating part of the storm
		  |				} catch {
		  |					case t: Throwable => errors.add(t.toString)
		  |				}
		  |				()
		  |			})
		  |		}
		  |		val readers = (1 to 2).map { _ =>
		  |			new Thread(() => {
		  |				try {
		  |					// TODO: the reading part of the storm, if any
		  |				} catch {
		  |					case t: Throwable => errors.add(t.toString)
		  |				}
		  |				()
		  |			})
		  |		}
		  |
		  |		val all = workers ++ readers
		  |		all.foreach(_.start())
		  |		all.foreach(_.join())
		  |
		  |		check("no exceptions during the storm")(errors.isEmpty)
		  |		// TODO: the checks of the final state
		  |
		  |""".stripMargin + Verdict)

	val Flavors: List[Flavor] = List(Main, Actors, Priv, Stress)
}
