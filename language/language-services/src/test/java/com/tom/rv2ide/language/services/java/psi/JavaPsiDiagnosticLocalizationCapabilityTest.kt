package com.tom.rv2ide.language.services.java.psi

import com.tom.rv2ide.app.BaseApplication
import com.tom.rv2ide.language.services.java.diagnostics.JavaDiagnosticsInterop
import com.tom.rv2ide.language.services.kotlin.backend.analysis.KotlinAnalysisTestSupport.analysisApiJar
import com.tom.rv2ide.language.services.kotlin.backend.analysis.KotlinAnalysisTestSupport.awaitStage
import com.tom.rv2ide.language.services.kotlin.backend.analysis.KotlinAnalysisTestSupport.fixturePath
import com.tom.rv2ide.language.services.kotlin.backend.analysis.KotlinAnalysisTestSupport.prepareAnalysisPaths
import com.tom.rv2ide.language.services.kotlin.backend.analysis.KotlinAnalysisTestSupport.runAnalysis
import com.tom.rv2ide.language.services.kotlin.backend.analysis.KotlinAnalysisTestSupport.withWorkspace
import com.tom.rv2ide.language.services.kotlin.backend.analysis.environment.LiveAnalysisEnvironment
import com.tom.rv2ide.language.services.kotlin.backend.analysis.environment.analysisRead
import com.tom.rv2ide.language.services.kotlin.backend.analysis.scheduler.AnalysisApiGuard
import com.tom.rv2ide.language.services.kotlin.backend.analysis.services.onJavaDocumentEdt
import com.tom.rv2ide.language.services.kotlin.classpath.KotlinProjectClasspathProvider
import com.tom.rv2ide.lsp.models.DiagnosticItem
import com.tom.rv2ide.progress.ICancelChecker
import com.tom.rv2ide.preferences.internal.GeneralPreferences
import com.tom.rv2ide.projects.FileManager
import com.tom.rv2ide.projects.models.ActiveDocumentSnapshot
import java.nio.file.Files
import org.jetbrains.kotlin.com.intellij.DynamicBundle
import org.jetbrains.kotlin.com.intellij.codeInsight.daemon.JavaErrorBundle
import org.jetbrains.kotlin.com.intellij.java.JavaBundle
import org.jetbrains.kotlin.com.intellij.l10n.LocalizationStateService
import org.jetbrains.kotlin.com.intellij.openapi.application.ApplicationManager
import org.jetbrains.kotlin.com.intellij.openapi.fileEditor.FileDocumentManager
import org.jetbrains.kotlin.com.intellij.openapi.util.Computable
import org.jetbrains.kotlin.com.intellij.psi.PsiDocumentManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@Config(application = BaseApplication::class)
@LooperMode(LooperMode.Mode.PAUSED)
class JavaPsiDiagnosticLocalizationCapabilityTest {
  @Test
  fun switchesOfficialMessagesAndParserErrorsWithoutChangingDocumentIdentity() = withWorkspace {
    val prefix = "app/src/main/java/com/tom/rv2ide/testing/kotlinfixture/app/"
    val path = fixturePath("${prefix}AcsDiagnosticLocale.java")
    val syntaxPath = fixturePath("${prefix}AcsDiagnosticLocaleSyntax.java")
    val paths = listOf(path, syntaxPath)
    val previous = paths.associateWith { if (Files.exists(it)) Files.readAllBytes(it) else null }
    val disk = "package com.tom.rv2ide.testing.kotlinfixture.app; public class AcsDiagnosticLocale {}"
    val syntaxDisk = "package com.tom.rv2ide.testing.kotlinfixture.app; class AcsDiagnosticLocaleSyntax {}"
    val content = """
        package com.tom.rv2ide.testing.kotlinfixture.app;
        public class AcsDiagnosticLocale {
          int discarded() { return 1; }
          void use() {
            discarded();
            int deadLocal = 1;
            missing();
            stableLabel: {}
          }
        }
    """.trimIndent()
    val syntax = "package com.tom.rv2ide.testing.kotlinfixture.app; class AcsDiagnosticLocaleSyntax { void broken() { int value = ; } }"
    try {
      Files.write(path, disk.toByteArray())
      Files.write(syntaxPath, syntaxDisk.toByteArray())
      openDocument(path, content, version = 1, revision = 4201L)
      openDocument(syntaxPath, syntax, version = 1, revision = 4202L)
      prepareAnalysisPaths()
      val environment = runAnalysis { LiveAnalysisEnvironment(KotlinProjectClasspathProvider(workspace), analysisApiJar()) }
      try {
        val started = runAnalysis { environment.start() }
        assertTrue(environment.startFailure?.stackTraceToString(), started)
        val localization = ApplicationManager.getApplication().getService(LocalizationStateService::class.java)
        val previousLocale = localization.selectedLocale
        val previousPreference = GeneralPreferences.selectedLocale
        fun switch(locale: String) = awaitStage(onJavaDocumentEdt { localization.setSelectedLocale(locale) })
        fun preference(locale: String?) = awaitStage(onJavaDocumentEdt { GeneralPreferences.selectedLocale = locale })
        fun <T> read(action: () -> T): T = runAnalysis {
          AnalysisApiGuard.withAccess(ICancelChecker.NOOP) {
            ApplicationManager.getApplication().runReadAction(Computable { environment.project.analysisRead(action) })
          }
        }
        fun prepare(snapshot: ActiveDocumentSnapshot) = awaitStage(onJavaDocumentEdt {
          environment.javaFiles.onJavaChange(
              snapshot.file, snapshot, environment.javaSourceIndex.prepareDocument(snapshot), saved = false,
          )
        }.thenCompose { it })
        fun diagnostics(snapshot: ActiveDocumentSnapshot): List<DiagnosticItem> = runAnalysis {
          when (val result = JavaDiagnosticsInterop.diagnostics(snapshot.file, ICancelChecker.NOOP, snapshot.version, snapshot.revision)) {
            is JavaDiagnosticsInterop.Result.Success -> result.diagnostics
            is JavaDiagnosticsInterop.Result.Failure -> throw result.error
            JavaDiagnosticsInterop.Result.Unavailable -> error("Java diagnostics unavailable")
          }
        }
        JavaDiagnosticsInterop.register(environment.javaDiagnosticsResolver)
        try {
          switch("en")
          val snapshot = requireNotNull(FileManager.getActiveDocumentSnapshot(path))
          val syntaxSnapshot = requireNotNull(FileManager.getActiveDocumentSnapshot(syntaxPath))
          val initialPublication = prepare(snapshot)
          runAnalysis { initialPublication.publish() }
          val syntaxPublication = prepare(syntaxSnapshot)
          runAnalysis { syntaxPublication.publish() }
          val originalFile = read { requireNotNull(environment.javaFiles.currentFile(path, 1, 4201L)) }
          val originalDocument = read { requireNotNull(FileDocumentManager.getInstance().getCachedDocument(originalFile.virtualFile)) }
          val documentStamp = originalDocument.modificationStamp
          val english = diagnostics(snapshot)
          val englishSyntax = diagnostics(syntaxSnapshot).filter { it.code == "java.parser.error" }
          assertTrue(englishSyntax.isNotEmpty())
          assertEquals("Variable 'deadLocal' is never used", english.single { it.code == "unused" }.message)
          assertEquals("Return value of the method is never used", english.single { it.code == "UnusedReturnValue" }.message)
          val untranslated = JavaBundle.message("inspection.unused.display.name")
          val before = requireNotNull(JavaDiagnosticsInterop.currentGeneration())
          switch("en")
          assertEquals(before, JavaDiagnosticsInterop.currentGeneration())

          preference("zh-rCN")
          assertEquals("zh-CN", DynamicBundle.getLocale().toLanguageTag())
          assertEquals(false, localization.isRestartRequired)
          assertTrue(requireNotNull(JavaDiagnosticsInterop.currentGeneration()) > before)
          val chinese = diagnostics(snapshot)
          val chineseSyntax = diagnostics(syntaxSnapshot).filter { it.code == "java.parser.error" }
          val actualDiagnostics = chinese.joinToString(separator = "\n") {
              "${it.code}: ${it.message} @ ${it.range}"
            }
            assertTrue(
                "Expected official unused, unused-return-value, ambiguous-no-match, and unused-label diagnostics with Chinese messages; actual:\n$actualDiagnostics",
                chinese.singleOrNull { it.code == "unused" }?.message == "变量“deadLocal”从未使用" &&
                    chinese.singleOrNull { it.code == "UnusedReturnValue" }?.message == "方法的返回值从未使用" &&
                    chinese.singleOrNull { it.code == "call.ambiguous.no.match" }?.message == "无法解析方法“missing” (位于“AcsDiagnosticLocale”中)" &&
                    chinese.singleOrNull { it.code == "UnusedLabel" }?.message?.contains("未使用") == true,
            )
          assertEquals(english.map { it.code to it.range }, chinese.map { it.code to it.range })
          assertEquals("变量“deadLocal”从未使用", chinese.single { it.code == "unused" }.message)
          assertEquals("方法的返回值从未使用", chinese.single { it.code == "UnusedReturnValue" }.message)
          assertEquals("无法解析方法“missing” (位于“AcsDiagnosticLocale”中)", chinese.single { it.code == "call.ambiguous.no.match" }.message)
          assertTrue(chinese.single { it.code == "UnusedLabel" }.message.contains("未使用"))
          assertEquals(englishSyntax.map { it.range }, chineseSyntax.map { it.range })
          assertTrue(chineseSyntax.any { it.message == "需要表达式" })
          assertNotEquals(englishSyntax.map { it.message }, chineseSyntax.map { it.message })
          assertEquals(untranslated, JavaBundle.message("inspection.unused.display.name"))
          assertEquals("变量“deadLocal”从未使用", JavaErrorBundle.message("local.variable.is.never.used", "deadLocal"))
          assertEquals(snapshot, FileManager.getActiveDocumentSnapshot(path))
          assertEquals(syntaxSnapshot, FileManager.getActiveDocumentSnapshot(syntaxPath))
          read {
            assertSame(originalFile, environment.javaFiles.currentFile(path, 1, 4201L))
            assertSame(originalDocument, FileDocumentManager.getInstance().getCachedDocument(originalFile.virtualFile))
            assertEquals(documentStamp, originalDocument.modificationStamp)
            assertTrue(PsiDocumentManager.getInstance(environment.project).isCommitted(originalDocument))
            assertEquals(content, originalFile.text)
          }
          preference("en")
          assertEquals(english, diagnostics(snapshot))
          assertEquals(englishSyntax, diagnostics(syntaxSnapshot).filter { it.code == "java.parser.error" })

          val updated = syntax.replace("value = ;", "value = ; int second = ;")
          changeDocument(syntaxPath, syntax, updated, version = 2, revision = 4203L)
          val editedSnapshot = requireNotNull(FileManager.getActiveDocumentSnapshot(syntaxPath))
          val publication = prepare(editedSnapshot)
          read { assertTrue(environment.javaFiles.isAwaitingPublication(syntaxPath)) }
          switch("zh-CN")
          runAnalysis { publication.publish() }
          val editedErrors = diagnostics(editedSnapshot).filter { it.code == "java.parser.error" }
          assertEquals(2, editedErrors.size)
          assertTrue(editedErrors.all { it.message == "需要表达式" })
          assertFalse(read { environment.javaFiles.isAwaitingPublication(syntaxPath) })
          assertEquals(editedSnapshot, FileManager.getActiveDocumentSnapshot(syntaxPath))
          switch("fr-FR")
          assertEquals("en", DynamicBundle.getLocale().language)
          assertEquals(english, diagnostics(snapshot))
          assertEquals(disk, Files.readAllBytes(path).decodeToString())
          assertEquals(syntaxDisk, Files.readAllBytes(syntaxPath).decodeToString())
        } finally {
          try {
            preference(previousPreference)
            switch(previousLocale)
          } finally {
            JavaDiagnosticsInterop.unregister(environment.javaDiagnosticsResolver)
          }
        }
      } finally {
        runAnalysis { environment.close() }
      }
    } finally {
      paths.forEach { file ->
        closeDocument(file)
        val bytes = previous[file]
        if (bytes == null) Files.deleteIfExists(file) else Files.write(file, bytes)
      }
    }
  }
}