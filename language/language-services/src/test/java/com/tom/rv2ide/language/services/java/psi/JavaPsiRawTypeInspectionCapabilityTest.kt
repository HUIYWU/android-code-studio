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
import com.tom.rv2ide.language.services.kotlin.classpath.KotlinProjectClasspathProvider
import com.tom.rv2ide.lsp.models.DiagnosticItem
import com.tom.rv2ide.lsp.models.DiagnosticSeverity
import com.tom.rv2ide.lsp.models.LineIndex
import com.tom.rv2ide.models.Range
import com.tom.rv2ide.progress.ICancelChecker
import java.nio.file.Files
import org.jetbrains.kotlin.com.intellij.codeInspection.CommonQuickFixBundle
import org.jetbrains.kotlin.com.intellij.codeInspection.InspectionEngine
import org.jetbrains.kotlin.com.intellij.codeInspection.InspectionManager
import org.jetbrains.kotlin.com.intellij.codeInspection.LocalInspectionToolSession
import org.jetbrains.kotlin.com.intellij.codeInspection.ProblemsHolder
import org.jetbrains.kotlin.com.intellij.codeInspection.miscGenerics.RawUseOfParameterizedTypeInspection
import org.jetbrains.kotlin.com.intellij.java.JavaBundle
import org.jetbrains.kotlin.com.intellij.lang.annotation.HighlightSeverity
import org.jetbrains.kotlin.com.intellij.openapi.application.ApplicationManager
import org.jetbrains.kotlin.com.intellij.openapi.util.Computable
import org.jetbrains.kotlin.com.intellij.psi.PsiJavaFile
import org.jetbrains.kotlin.com.intellij.psi.PsiNewExpression
import org.jetbrains.kotlin.com.intellij.psi.util.PsiTreeUtil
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
class JavaPsiRawTypeInspectionCapabilityTest {
  @Test
  fun publishesRawTypeWarningsAndComputesDiamondFixWithoutEditingSource() {
    withWorkspace {
      val path = fixturePath("app/src/main/java/com/tom/rv2ide/testing/kotlinfixture/app/JavaPsiRawTypeInspection.java")
      val previousDisk = if (Files.exists(path)) Files.readAllBytes(path) else null
      val disk = "package com.tom.rv2ide.testing.kotlinfixture.app;\nclass JavaPsiRawTypeInspection {}"
      val content = """
          package com.tom.rv2ide.testing.kotlinfixture.app;

          import java.util.ArrayList;
          import java.util.List;

          class JavaPsiRawTypeInspection {
            List<String> construct() {
              List<String> result = new ArrayList();
              return result;
            }

            int declaration(List<String> source) {
              List untyped = source;
              return untyped.size();
            }

            int castSize(Object source) {
              return ((List) source).size();
            }

            boolean testType(Object source) {
              return source instanceof List;
            }

            @SuppressWarnings("rawtypes")
            List<String> preserveUnchecked(List raw) {
              List<String> checked = raw;
              return checked;
            }
          }
      """.trimIndent()
      val edited = content.replace("new ArrayList()", "new ArrayList<>()")
      try {
        Files.write(path, disk.toByteArray())
        openDocument(path, content, version = 1, revision = 3601L)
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
            fun <T> read(action: () -> T): T = AnalysisApiGuard.withAccess(ICancelChecker.NOOP) {
              ApplicationManager.getApplication().runReadAction(Computable { environment.project.analysisRead(action) })
            }

            assertWarnings(content, diagnostics(1, 3601L), rawConstructor = true)
            read {
              val file = requireNotNull(environment.javaFiles.currentFile(path, 1, 3601L))
              assertTrue(file.isPhysical)
              assertEquals(content, file.text)
              assertDiamondFix(file)
              assertSame(file, environment.javaFiles.currentFile(path, 1, 3601L))
              assertEquals(content, file.text)
            }

            changeDocument(path, content, edited, version = 2, revision = 3602L)
            environment.javaFiles.refresh(path)
            assertWarnings(edited, diagnostics(2, 3602L), rawConstructor = false)
            read { assertEquals(edited, requireNotNull(environment.javaFiles.currentFile(path, 2, 3602L)).text) }
            assertNull(resolver.diagnostics(path, ICancelChecker.NOOP, 1, 3601L))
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

  private fun assertDiamondFix(file: PsiJavaFile) {
    val method = file.classes.single().findMethodsByName("construct", false).single()
    val expression = requireNotNull(PsiTreeUtil.findChildOfType(method, PsiNewExpression::class.java))
    val reference = requireNotNull(expression.classReference)
    val inspection = RawUseOfParameterizedTypeInspection()
    val holder = ProblemsHolder(InspectionManager.getInstance(file.project), file, true)
    val session = LocalInspectionToolSession(file, file.textRange, file.textRange, HighlightSeverity.INFORMATION)
    val visitor = InspectionEngine.createVisitor(inspection, holder, true, session)
    inspection.inspectionStarted(session, true)
    try {
      expression.accept(visitor)
    } finally {
      inspection.inspectionFinished(session, holder)
    }
    val problem = holder.results.single()
    assertSame(reference, problem.psiElement)
    assertEquals(CommonQuickFixBundle.message("fix.insert.x", "<>"), requireNotNull(problem.fixes).single().familyName)
    assertEquals("new ArrayList()", expression.text)
  }

  private fun assertWarnings(content: String, diagnostics: List<DiagnosticItem>, rawConstructor: Boolean) {
    assertTrue(diagnostics.toString(), diagnostics.none { it.severity == DiagnosticSeverity.ERROR })
    val code = "RawUseOfParameterizedType"
    val warnings = diagnostics.filter { it.code == code }
    val index = LineIndex.from(content)
    val template = JavaBundle.message("inspection.raw.use.of.parameterized.type.problem.descriptor")
    fun warning(context: String, text: String, offset: Int = 0): DiagnosticItem {
      val match = content.indexOf(context)
      check(match >= 0) { "Missing $context in fixture" }
      val start = match + offset
      return DiagnosticItem(
          message = template.replace("<code>#ref</code>", "'$text'").replace(" #loc", ""),
          code = code,
          range = Range(index.indexToPosition(start), index.indexToPosition(start + text.length)),
          source = "java-inspection",
          severity = DiagnosticSeverity.WARNING,
      )
    }

    val expected = buildList {
      if (rawConstructor) add(warning("new ArrayList()", "ArrayList", "new ".length))
      add(warning("List untyped", "List"))
      add(warning("(List) source", "List", "(".length))
    }
    assertEquals(expected, warnings)
    assertTrue(warnings.all { it.extra.javaClass == Any::class.java })

    val uncheckedLine = index.indexToPosition(content.indexOf("List<String> checked = raw;")).line
    val unchecked = diagnostics.single { it.code == "UNCHECKED_WARNING" && it.range.start.line == uncheckedLine }
    assertEquals("java-inspection", unchecked.source)
    assertEquals(DiagnosticSeverity.WARNING, unchecked.severity)
  }
}