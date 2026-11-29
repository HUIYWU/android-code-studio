package com.tom.rv2ide.language.services.java.formatting

import com.tom.rv2ide.language.services.kotlin.backend.analysis.environment.KotlinApplicationEnvironmentPin
import com.tom.rv2ide.language.services.kotlin.backend.analysis.scheduler.AnalysisApiGuard
import com.tom.rv2ide.lsp.models.CodeFormatResult
import com.tom.rv2ide.lsp.models.FormatCodeParams
import com.tom.rv2ide.lsp.models.IndexedTextEdit
import com.tom.rv2ide.models.Range
import com.tom.rv2ide.progress.ICancelChecker
import org.jetbrains.kotlin.K1Deprecation
import org.jetbrains.kotlin.analysis.api.KaExperimentalApi
import org.jetbrains.kotlin.analysis.api.KaImplementationDetail
import org.jetbrains.kotlin.analysis.api.standalone.base.projectStructure.ApplicationServiceRegistration
import org.jetbrains.kotlin.analysis.api.standalone.base.projectStructure.StandaloneProjectFactory
import org.jetbrains.kotlin.cli.common.CLIConfigurationKeys
import org.jetbrains.kotlin.cli.jvm.compiler.KotlinCoreApplicationEnvironmentMode
import org.jetbrains.kotlin.com.intellij.formatting.FormatTextRanges
import org.jetbrains.kotlin.com.intellij.formatting.FormatterEx
import org.jetbrains.kotlin.com.intellij.formatting.FormatterTagHandler
import org.jetbrains.kotlin.com.intellij.formatting.FormattingContext
import org.jetbrains.kotlin.com.intellij.formatting.FormattingMode
import org.jetbrains.kotlin.com.intellij.lang.java.JavaFormattingModelBuilder
import org.jetbrains.kotlin.com.intellij.lang.java.JavaLanguage
import org.jetbrains.kotlin.com.intellij.mock.MockProject
import org.jetbrains.kotlin.com.intellij.openapi.editor.impl.DocumentImpl
import org.jetbrains.kotlin.com.intellij.openapi.util.Disposer
import org.jetbrains.kotlin.com.intellij.openapi.util.TextRange
import org.jetbrains.kotlin.com.intellij.openapi.util.text.StringUtil
import org.jetbrains.kotlin.com.intellij.psi.PsiFileFactory
import org.jetbrains.kotlin.com.intellij.psi.PsiJavaFile
import org.jetbrains.kotlin.com.intellij.psi.codeStyle.ProjectCodeStyleSettingsManager
import org.jetbrains.kotlin.com.intellij.psi.formatter.DocumentBasedFormattingModel
import org.jetbrains.kotlin.com.intellij.util.text.TextRangeUtil
import org.jetbrains.kotlin.config.CompilerConfiguration

@OptIn(KaExperimentalApi::class, KaImplementationDetail::class, K1Deprecation::class)
internal class StandaloneJavaFormatter(private val intellijPluginRoot: String) : AutoCloseable {
  private val disposable = Disposer.newDisposable("acs-standalone-java-formatter")
  private val project by lazy(LazyThreadSafetyMode.NONE) { createProject() }
  private val modelBuilder = JavaFormattingModelBuilder()
  private var closed = false

  fun organizeImports(
      source: String,
      googleOrder: Boolean,
      cancelChecker: ICancelChecker = ICancelChecker.NOOP,
  ): IndexedTextEdit? = AnalysisApiGuard.withAccess(cancelChecker) {
    check(!closed)
    collectJavaImportOrderEdit(parseJava(source), source, googleOrder, cancelChecker)
  }

  fun formatEdits(params: FormatCodeParams): CodeFormatResult {
    val source = params.content.toString()
    val range = params.range.takeUnless { it === Range.NONE }?.let {
      TextRange(it.start.requireIndex(), it.end.requireIndex())
    }
    val formatted = format(source, range)
    if (formatted === source) return CodeFormatResult.NONE

    val edits = collectJavaWhitespaceEdits(source, formatted)
    return CodeFormatResult(isIndexed = true, indexedTextEdits = edits)
  }

  fun format(
      source: String,
      range: TextRange? = null,
      cancelChecker: ICancelChecker = ICancelChecker.NOOP,
  ): String = AnalysisApiGuard.withAccess(cancelChecker) {
    check(!closed)
    val sourceRange = range ?: TextRange(0, source.length)
    require(sourceRange.startOffset >= 0 && sourceRange.endOffset <= source.length)
    if (sourceRange.isEmpty) return@withAccess source

    val input = normalize(source, sourceRange)
    val project = this.project
    val manager = project.getService(ProjectCodeStyleSettingsManager::class.java)
    val settings = manager.createSettings()
    val file = parseJava(input.text)
    val document = DocumentImpl(input.text, true)
    manager.runWithLocalSettings(settings, Runnable {
      val context = FormattingContext.create(file, input.range, settings, FormattingMode.REFORMAT)
      val originalModel = modelBuilder.createModel(context)
      val model = DocumentBasedFormattingModel(originalModel, document, project, settings, file.fileType, file)
      val ranges = FormatTextRanges(input.range, true)
      if (settings.FORMATTER_TAGS_ENABLED) {
        val enabled = FormatterTagHandler(settings).getEnabledRanges(file.node, file.textRange)
        ranges.setDisabledRanges(TextRangeUtil.excludeRanges(file.textRange, enabled).toList())
      }
      cancelChecker.abortIfCancelled()
      FormatterEx.getInstanceEx().format(model, settings, settings.getIndentOptions(file.fileType), ranges)
    })
    cancelChecker.abortIfCancelled()

    if (StringUtil.equals(document.charsSequence, input.text)) {
      source
    } else {
      StringUtil.convertLineSeparators(document.text, input.separator)
    }
  }

  private fun parseJava(source: String): PsiJavaFile =
      PsiFileFactory.getInstance(project)
          .createFileFromText("Format.java", JavaLanguage.INSTANCE, source, false, false) as PsiJavaFile

  override fun close() = AnalysisApiGuard.withAccess(ICancelChecker.NOOP) {
    if (!closed) {
      closed = true
      Disposer.dispose(disposable)
    }
  }

  private fun createProject(): MockProject {
    val configuration = CompilerConfiguration().apply {
      put(CLIConfigurationKeys.INTELLIJ_PLUGIN_ROOT, intellijPluginRoot)
    }
    val environment = StandaloneProjectFactory.createProjectEnvironment(
        disposable, KotlinCoreApplicationEnvironmentMode.Production, configuration,
    )
    KotlinApplicationEnvironmentPin.ensure(configuration)
    val application = environment.environment.application
    ApplicationServiceRegistration.registerWithCustomRegistration(
        application, listOf(StandaloneJavaFormattingRegistrar),
    ) {
      StandaloneJavaFormattingRegistrar.registerApplicationServices(application)
    }
    return environment.project.also { project ->
      project.registerService(ProjectCodeStyleSettingsManager::class.java, ProjectCodeStyleSettingsManager(project))
    }
  }

  private fun normalize(source: String, range: TextRange): NormalizedSource {
    if ('\r' !in source) return NormalizedSource(source, range, "\n")
    var separator: String? = null
    var start = range.startOffset
    var end = range.endOffset
    var offset = 0
    while (offset < source.length) {
      val at = offset++
      val current = when (source[at]) {
        '\n' -> "\n"
        '\r' -> if (source.getOrNull(offset) == '\n') {
          require(range.startOffset != offset && range.endOffset != offset) { "Selection splits CRLF" }
          if (at < range.startOffset) start--
          if (at < range.endOffset) end--
          offset++
          "\r\n"
        } else {
          "\r"
        }
        else -> continue
      }
      require(separator == null || separator == current) { "Mixed Java line separators" }
      separator = current
    }
    return NormalizedSource(StringUtil.convertLineSeparators(source), TextRange(start, end), checkNotNull(separator))
  }

  private data class NormalizedSource(val text: String, val range: TextRange, val separator: String)
}
