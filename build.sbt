val _scalaVersion = "3.9.0"

ThisBuild / organization := "io.github.makingthematrix"
name := "signals3"
ThisBuild / homepage := Some(url("https://github.com/makingthematrix/signals3"))
ThisBuild / licenses := Seq("GPL 3.0" -> url("https://www.gnu.org/licenses/gpl-3.0.en.html"))
ThisBuild / scalaVersion := _scalaVersion
ThisBuild / versionScheme := Some("semver-spec")
Test / scalaVersion := _scalaVersion
ThisBuild / description := "A lightweight event streaming library for Scala"

val standardOptions = Seq(
  "-deprecation",
  "-feature",
  "-unchecked",
  "-encoding",
  "utf8"
)

val scala3Options = Seq(
  "-explain",
  "-Wunused:all",
  "-no-indent"
)

scmInfo := Some(
  ScmInfo(
    url("https://github.com/makingthematrix/signals3"),
    "scm:git:git@github.com:makingthematrix/signals3.git"
  )
)

developers := List(
  Developer(
    "makingthematrix",
    "Maciej Gorywoda",
    "makingthematrix@protonmail.com",
    url("https://github.com/makingthematrix"))
)

lazy val root = (project in file("."))
  .settings(
    name := "signals3",
    libraryDependencies ++= Seq(
      "org.scalameta" %% "munit" % "1.3.6" % Test,
      "com.lihaoyi" %% "upickle" % "4.4.3" % Test
    ),
    scalacOptions ++= standardOptions ++ scala3Options
  )

testFrameworks += new TestFramework("munit.Framework")
Test / parallelExecution := true
fork := true
Test / fork := true

javaOptions ++= Seq("--sun-misc-unsafe-memory-access=allow")

// new setting for the Central Portal
ThisBuild / publishTo := {
  val centralSnapshots = "https://central.sonatype.com/repository/maven-snapshots/"
  if (isSnapshot.value) Some("central-snapshots" at centralSnapshots)
  else localStaging.value
}
// Remove all additional repository other than Maven Central from POM
ThisBuild / pomIncludeRepository := { _ => false }
ThisBuild / publishMavenStyle := true
ThisBuild / exportJars := true
ThisBuild / isSnapshot := false

credentials += Credentials(Path.userHome / ".sbt" / "sonatype_central_credentials")

ThisBuild / sbtPluginPublishLegacyMavenStyle := false
// sbt publishSigned
// sbt sonaUpload
// sbt sonaRelease

Compile / packageBin / packageOptions +=
  Package.ManifestAttributes("Automatic-Module-Name" -> "signals3")

// The optional log4s backend. A separate module, so the core keeps no dependency on log4s;
// it depends on the core project and on log4s. Deliberately NOT aggregated into root:
// the everyday root commands (compile, test, the scripts) keep their current meaning, and
// the module is built and tested explicitly with `sbt signals3Log4s/test`.
lazy val signals3Log4s = (project in file("signals3-log4s"))
  .dependsOn(root)
  .settings(
    name := "signals3-log4s",
    description := "The optional log4s backend for signals3",
    libraryDependencies ++= Seq(
      "org.log4s" %% "log4s" % "1.10.0",
      "org.scalameta" %% "munit" % "1.3.6" % Test,
      // log4s 1.10.0 targets slf4j-api 1.7.x, so the test backend must be logback 1.2.x
      "ch.qos.logback" % "logback-classic" % "1.2.13" % Test
    ),
    scalacOptions ++= standardOptions ++ scala3Options,
    Compile / packageBin / packageOptions +=
      Package.ManifestAttributes("Automatic-Module-Name" -> "signals3.log4s")
  )
