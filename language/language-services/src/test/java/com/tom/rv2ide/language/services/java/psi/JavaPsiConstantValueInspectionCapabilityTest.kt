package com.tom.rv2ide.language.services.java.psi

import com.tom.rv2ide.app.BaseApplication
import com.tom.rv2ide.language.services.kotlin.backend.analysis.KotlinAnalysisTestSupport.analysisApiJar
import com.tom.rv2ide.language.services.kotlin.backend.analysis.KotlinAnalysisTestSupport.fixturePath
import com.tom.rv2ide.language.services.kotlin.backend.analysis.KotlinAnalysisTestSupport.prepareAnalysisPaths
import com.tom.rv2ide.language.services.kotlin.backend.analysis.KotlinAnalysisTestSupport.runAnalysis
import com.tom.rv2ide.language.services.kotlin.backend.analysis.KotlinAnalysisTestSupport.withWorkspace
import com.tom.rv2ide.language.services.kotlin.backend.analysis.environment.LiveAnalysisEnvironment
import com.tom.rv2ide.language.services.kotlin.backend.analysis.environment.analysisRead
import com.tom.rv2ide.language.services.kotlin.backend.analysis.scheduler.AnalysisApiGuard
import com.tom.rv2ide.language.services.kotlin.backend.analysis.source.LiveJavaDiagnosticsResolver
import com.tom.rv2ide.language.services.kotlin.backend.analysis.source.withJavaDiagnosticProgress
import com.tom.rv2ide.language.services.kotlin.classpath.KotlinProjectClasspathProvider
import com.tom.rv2ide.lsp.models.DiagnosticItem
import com.tom.rv2ide.lsp.models.DiagnosticSeverity
import com.tom.rv2ide.lsp.models.LineIndex
import com.tom.rv2ide.models.Range
import com.tom.rv2ide.progress.ICancelChecker
import java.nio.file.Files
import org.jetbrains.kotlin.com.intellij.codeInspection.InspectionEngine
import org.jetbrains.kotlin.com.intellij.codeInspection.InspectionManager
import org.jetbrains.kotlin.com.intellij.codeInspection.LocalInspectionToolSession
import org.jetbrains.kotlin.com.intellij.codeInspection.LocalQuickFix
import org.jetbrains.kotlin.com.intellij.codeInspection.ProblemHighlightType
import org.jetbrains.kotlin.com.intellij.codeInspection.ProblemsHolder
import org.jetbrains.kotlin.com.intellij.codeInspection.UpdateInspectionOptionFix
import org.jetbrains.kotlin.com.intellij.codeInspection.dataFlow.ConstantValueInspection
import org.jetbrains.kotlin.com.intellij.codeInspection.dataFlow.fix.FindDfaProblemCauseFix
import org.jetbrains.kotlin.com.intellij.java.analysis.JavaAnalysisBundle
import org.jetbrains.kotlin.com.intellij.lang.annotation.HighlightSeverity
import org.jetbrains.kotlin.com.intellij.modcommand.ModCommandService
import org.jetbrains.kotlin.com.intellij.openapi.application.ApplicationManager
import org.jetbrains.kotlin.com.intellij.openapi.util.Computable
import org.jetbrains.kotlin.com.intellij.psi.PsiIfStatement
import org.jetbrains.kotlin.com.intellij.psi.PsiJavaFile
import org.jetbrains.kotlin.com.intellij.psi.PsiReturnStatement
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = BaseApplication::class)
class JavaPsiConstantValueInspectionCapabilityTest {
  @Test
  fun publishesFlowSensitiveWarningsAndBuildsOnTheFlyFixes() {
    withWorkspace {
      val path = fixturePath("app/src/main/java/com/tom/rv2ide/testing/kotlinfixture/app/JavaPsiConstantValueInspection.java")
      val previousDisk = if (Files.exists(path)) Files.readAllBytes(path) else null
      val disk = "package com.tom.rv2ide.testing.kotlinfixture.app;\nclass JavaPsiConstantValueInspection {}"
      val content = """
          package com.tom.rv2ide.testing.kotlinfixture.app;

          class JavaPsiConstantValueInspection {
            boolean condition(Object value) {
              if (value == null) return false;
              return value == null;
            }

            Object reference(Object knownNull) {
              if (knownNull == null) return knownNull;
              return new Object();
            }

            @SuppressWarnings("ConstantValue")
            Object suppressedCurrent(Object current) {
              if (current == null) return current;
              return new Object();
            }

            Object suppressedLegacy(Object legacy) {
              if (legacy == null) {
                //noinspection ConstantConditions
                return legacy;
              }
              return new Object();
            }

            void existingVisitor() {
              stableLabel: {}
            }
          }
      """.trimIndent()
      val edited = content.replace("    if (value == null) return false;\n", "")
      try {
        Files.write(path, disk.toByteArray())
        openDocument(path, content, version = 1, revision = 3701L)
        prepareAnalysisPaths()
        runAnalysis {
          val environment = LiveAnalysisEnvironment(KotlinProjectClasspathProvider(workspace), analysisApiJar())
          try {
            val started = environment.start()
            assertTrue(environment.startFailure?.stackTraceToString(), started)
            val resolver = LiveJavaDiagnosticsResolver(environment)
            fun diagnostics(version: Int, revision: Long) = requireNotNull(
                resolver.diagnostics(path, ICancelChecker.NOOP, version, revision),
            )

            assertWarnings(content, diagnostics(1, 3701L), conditionExpected = true)
            AnalysisApiGuard.withAccess(ICancelChecker.NOOP) {
              ApplicationManager.getApplication().runReadAction(Computable {
                environment.project.analysisRead {
                  val file = requireNotNull(environment.javaFiles.currentFile(path, 1, 3701L))
                  withJavaDiagnosticProgress(ICancelChecker.NOOP) { assertOnTheFlyFixes(file) }
                  assertEquals(content, file.text)
                }
              })
            }

            changeDocument(path, content, edited, version = 2, revision = 3702L)
            environment.javaFiles.refresh(path)
            assertWarnings(edited, diagnostics(2, 3702L), conditionExpected = false)
            assertNull(resolver.diagnostics(path, ICancelChecker.NOOP, 1, 3701L))
            assertEquals(disk, Files.readAllBytes(path).decodeToString())
          } finally {
            environment.close()
          }
        }
      } finally {
        closeDocument(path)
        if (previousDisk == null) Files.deleteIfExists(path) else Files.write(path, previousDisk)
      }
    }
  }

  private fun assertOnTheFlyFixes(file: PsiJavaFile) {
    val method = file.classes.single().findMethodsByName("reference", false).single()
    val branch = requireNotNull(method.body).statements.first() as PsiIfStatement
    val reference = requireNotNull((branch.thenBranch as PsiReturnStatement).returnValue)
    val inspection = ConstantValueInspection()
    val holder = ProblemsHolder(InspectionManager.getInstance(file.project), file, true)
    val session = LocalInspectionToolSession(file, file.textRange, file.textRange, HighlightSeverity.INFORMATION)
    val visitor = InspectionEngine.createVisitor(inspection, holder, true, session)
    inspection.inspectionStarted(session, true)
    try {
      reference.accept(visitor)
    } finally {
      inspection.inspectionFinished(session, holder)
    }
    val problem = holder.results.single()
    assertSame(reference, problem.psiElement)
    assertEquals(ProblemHighlightType.WEAK_WARNING, problem.highlightType)
    val fixes = requireNotNull(problem.fixes)
    assertEquals(1, fixes.count { it is FindDfaProblemCauseFix })
    val modCommandService = ModCommandService.getInstance()
    assertEquals(1, fixes.count { it is LocalQuickFix && modCommandService.unwrap(it) is UpdateInspectionOptionFix })
  }

  private fun assertWarnings(content: String, diagnostics: List<DiagnosticItem>, conditionExpected: Boolean) {
    assertTrue(diagnostics.toString(), diagnostics.none { it.severity == DiagnosticSeverity.ERROR })
    val code = "ConstantValue"
    val index = LineIndex.from(content)
    fun warning(text: String, messageKey: String, value: Any): DiagnosticItem {
      val offset = content.indexOf("return $text;")
      check(offset >= 0) { "Missing return $text in fixture" }
      val start = offset + "return ".length
      val message = JavaAnalysisBundle.message(messageKey, value)
          .replace("<code>", "'").replace("</code>", "'")
          .replace(" #loc", "").replace("#ref", text)
      return DiagnosticItem(
          message = message,
          code = code,
          range = Range(index.indexToPosition(start), index.indexToPosition(start + text.length)),
          source = "java-inspection",
          severity = DiagnosticSeverity.WARNING,
      )
    }
    val expected = buildList {
      if (conditionExpected) add(warning("value == null", "dataflow.message.constant.condition", 0))
      add(warning("knownNull", "dataflow.message.constant.value", "null"))
    }
    val warnings = diagnostics.filter { it.code == code }
    assertEquals(expected, warnings)
    assertTrue(warnings.all { it.extra.javaClass == Any::class.java })
    assertEquals(1, diagnostics.count { it.code == "UnusedLabel" })
  }
}
