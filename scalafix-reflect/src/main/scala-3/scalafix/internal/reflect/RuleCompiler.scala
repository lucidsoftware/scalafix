package scalafix.internal.reflect

import java.io.File
import java.net.URLClassLoader
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.util.Comparator

import dotty.tools.dotc.Compiler
import dotty.tools.dotc.Driver
import dotty.tools.dotc.Run
import dotty.tools.dotc.core.Contexts.Context
import dotty.tools.dotc.core.Contexts.ContextBase
import dotty.tools.dotc.reporting.StoreReporter
import dotty.tools.dotc.util.SourceFile
import dotty.tools.io.Directory
import dotty.tools.io.PlainDirectory
import metaconfig.ConfError
import metaconfig.Configured
import metaconfig.Input

// Only relies on compiler APIs that are stable across all supported Scala 3
// versions: classes such as `InteractiveDriver`, `VirtualDirectory` or
// `AbstractFileClassLoader` have a different signature, visibility or location
// across different versions of Scala 3.
class RuleCompiler(
    toolClasspath: URLClassLoader,
    targetDirectory: Option[File] = None
) {
  private val outputPath: Path = targetDirectory match {
    case Some(file) => file.toPath
    case None =>
      val tmp = Files.createTempDirectory("scalafix-rules")
      Runtime.getRuntime.addShutdownHook(
        new Thread(() => deleteRecursively(tmp))
      )
      tmp
  }

  val classpath: String =
    (toolClasspath.getURLs.map(url => Paths.get(url.toURI)) ++
      RuleCompilerClasspath.defaultClasspathPaths.map(_.toNIO))
      .mkString(File.pathSeparator)

  private val reporter: StoreReporter = new StoreReporter()

  private val ctx: Context = {
    val args = Array("-unchecked", "-deprecation", "-classpath", classpath)
    val rootCtx = new ContextBase().initialCtx
    // sources are passed to each run, not on the command line
    val driver = new Driver {
      override def sourcesRequired: Boolean = false
    }
    val setupCtx = driver
      .setup(args, rootCtx)
      .map { case (_, context) => context }
      .getOrElse(throw new IllegalArgumentException(args.mkString(" ")))
    setupCtx.fresh
      .setReporter(reporter)
      .setSetting(
        setupCtx.settings.outputDir,
        new PlainDirectory(new Directory(outputPath))
      )
  }

  private val compiler: Compiler = new Compiler()

  def compile(input: Input): Configured[ClassLoader] = {
    reporter.removeBufferedMessages(using ctx)
    val run: Run = compiler.newRun(using ctx)

    val source: SourceFile = input match {
      case Input.File(_, _) | Input.VirtualFile(_, _) =>
        SourceFile.virtual(input.path, input.text)
      case _ => throw RuntimeException("Invalid Input file")
    }

    run.compileSources(List(source))

    if (reporter.allErrors.isEmpty) {
      val classLoader =
        new URLClassLoader(Array(outputPath.toUri.toURL), toolClasspath)
      Configured.Ok(classLoader)
    } else {
      val lastError =
        "Error compiling rule(s) from source using Scala 3 compiler; " +
          "to use the Scala 2.x compiler instead, use the corresponding " +
          "scalafix-cli artifact"
      val errors = (reporter.allErrors.map(_.message) :+ lastError)
      ConfError.apply(errors.map(ConfError.message)).map(_.notOk).get
    }
  }

  private def deleteRecursively(path: Path): Unit =
    if (Files.exists(path))
      Files
        .walk(path)
        .sorted(Comparator.reverseOrder[Path]())
        .forEach(p => Files.deleteIfExists(p))
}
