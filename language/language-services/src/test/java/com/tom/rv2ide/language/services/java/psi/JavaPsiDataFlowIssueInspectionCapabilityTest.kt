package com.tom.rv2ide.language.services.java.psi

import com.tom.rv2ide.app.BaseApplication
import com.tom.rv2ide.language.services.kotlin.backend.analysis.KotlinAnalysisTestSupport.analysisApiJar
import com.tom.rv2ide.language.services.kotlin.backend.analysis.KotlinAnalysisTestSupport.fixturePath
import com.tom.rv2ide.language.services.kotlin.backend.analysis.KotlinAnalysisTestSupport.prepareAnalysisPaths
import com.tom.rv2ide.language.services.kotlin.backend.analysis.KotlinAnalysisTestSupport.runAnalysis
import com.tom.rv2ide.language.services.kotlin.backend.analysis.KotlinAnalysisTestSupport.withWorkspace
import com.tom.rv2ide.language.services.kotlin.backend.analysis.environment.LiveAnalysisEnvironment
import com.tom.rv2ide.language.services.kotlin.backend.analysis.environment.analysisRead
import com.tom.rv2ide.language.services.kotlin.backend.analysis.registrar.LiveFileBasedIndex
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
import org.jetbrains.kotlin.com.intellij.codeInspection.ProblemHighlightType
import org.jetbrains.kotlin.com.intellij.codeInspection.ProblemsHolder
import org.jetbrains.kotlin.com.intellij.codeInspection.dataFlow.DataFlowInspection
import org.jetbrains.kotlin.com.intellij.codeInspection.nullable.NullableStuffInspection
import org.jetbrains.kotlin.com.intellij.java.analysis.JavaAnalysisBundle
import org.jetbrains.kotlin.com.intellij.lang.annotation.HighlightSeverity
import org.jetbrains.kotlin.com.intellij.openapi.application.ApplicationManager
import org.jetbrains.kotlin.com.intellij.openapi.util.Computable
import org.jetbrains.kotlin.com.intellij.psi.PsiJavaFile
import org.jetbrains.kotlin.com.intellij.util.indexing.FileBasedIndex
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
class JavaPsiDataFlowIssueInspectionCapabilityTest {
  @Test
  fun publishesParameterWarningOnlyForTheResolvedNullCall() {
    withWorkspace {
      val dir = "app/src/main/java/com/tom/rv2ide/testing/kotlinfixture/app"
      val pkg = "package com.tom.rv2ide.testing.kotlinfixture.app;"
      val target = fixturePath("$dir/DataFlowIssueTarget.java")
      val caller = fixturePath("$dir/DataFlowIssueCaller.java")
      val previous = listOf(target, caller).associateWith { if (Files.exists(it)) Files.readAllBytes(it) else null }
      val targetDisk = "$pkg public class DataFlowIssueTarget {}"
      val callerDisk = "$pkg class DataFlowIssueCaller { int call(DataFlowIssueTarget t) { return t.acsRequireValue(null, true); } }"
      val failing = callerDisk.replace("null, true", "null, 5")
      val switched = callerDisk.replace("null, true", "null, false")
      val content = """
          $pkg

          public class DataFlowIssueTarget {
            public int acsRequireValue(Object required, int fallback) {
              if (required == null) throw new IllegalArgumentException();
              return fallback;
            }

            public int acsRequireValue(Object tolerant, boolean flag) {
              return tolerant == null || flag ? 1 : 0;
            }

            int bounds() {
              int[] only = new int[1];
              return only[3];
            }

            int possibleNull(boolean present) {
              int[] maybe = present ? new int[1] : null;
              return maybe[0];
            }

            @SuppressWarnings("DataFlowIssue")
            int suppressedCurrent() {
              int[] current = new int[1];
              return current[4];
            }

            int suppressedLegacy() {
              int[] legacy = new int[1];
              //noinspection ConstantConditions
              return legacy[5];
            }

            void existingVisitor() {
              stableLabel: {}
            }
          }
      """.trimIndent()
      val repaired = content.replace("only[3]", "only[0]")
      try {
        Files.write(target, targetDisk.toByteArray())
        Files.write(caller, callerDisk.toByteArray())
        openDocument(target, content, version = 1, revision = 3901L)
        openDocument(caller, failing, version = 1, revision = 3902L)
        prepareAnalysisPaths()
        runAnalysis {
          val env = LiveAnalysisEnvironment(KotlinProjectClasspathProvider(workspace), analysisApiJar())
          try {
            val started = env.start()
            assertTrue(env.startFailure?.stackTraceToString(), started)
            val resolver = LiveJavaDiagnosticsResolver(env)
            fun diagnostics(version: Int, revision: Long) = requireNotNull(
                resolver.diagnostics(target, ICancelChecker.NOOP, version, revision),
            )

            assertWarnings(content, diagnostics(1, 3901L), parameter = true, bounds = true)
            AnalysisApiGuard.withAccess(ICancelChecker.NOOP) {
              ApplicationManager.getApplication().runReadAction(Computable {
                env.project.analysisRead {
                  withJavaDiagnosticProgress(ICancelChecker.NOOP) {
                    (FileBasedIndex.getInstance() as LiveFileBasedIndex).withIdQueryCache {
                      assertNavigationFix(requireNotNull(env.javaFiles.currentFile(target, 1, 3901L)))
                    }
                  }
                }
              })
            }

            changeDocument(caller, failing, switched, version = 2, revision = 3903L)
            env.javaFiles.refresh(caller)
            assertWarnings(content, diagnostics(1, 3901L), parameter = false, bounds = true)

            changeDocument(target, content, repaired, version = 2, revision = 3904L)
            env.javaFiles.refresh(target)
            assertWarnings(repaired, diagnostics(2, 3904L), parameter = false, bounds = false)
            assertNull(resolver.diagnostics(target, ICancelChecker.NOOP, 1, 3901L))
            assertEquals(targetDisk, Files.readAllBytes(target).decodeToString())
            assertEquals(callerDisk, Files.readAllBytes(caller).decodeToString())
          } finally {
            env.close()
          }
        }
      } finally {
        closeDocument(caller)
        closeDocument(target)
        for ((path, bytes) in previous) {
          if (bytes == null) Files.deleteIfExists(path) else Files.write(path, bytes)
        }
      }
    }
  }

  private fun assertNavigationFix(file: PsiJavaFile) {
    val method = file.classes.single().findMethodsByName("acsRequireValue", false)
        .single { it.parameterList.parameters[1].type.canonicalText == "int" }
    val name = requireNotNull(method.parameterList.parameters[0].nameIdentifier)
    val inspection = DataFlowInspection()
    val holder = ProblemsHolder(InspectionManager.getInstance(file.project), file, true)
    val session = LocalInspectionToolSession(file, file.textRange, file.textRange, HighlightSeverity.INFORMATION)
    val visitor = InspectionEngine.createVisitor(inspection, holder, true, session)
    inspection.inspectionStarted(session, true)
    try {
      method.accept(visitor)
    } finally {
      inspection.inspectionFinished(session, holder)
    }
    val descriptor = holder.results.single()
    assertSame(name, descriptor.psiElement)
    assertEquals(ProblemHighlightType.GENERIC_ERROR_OR_WARNING, descriptor.highlightType)
    assertTrue(requireNotNull(descriptor.fixes).single() is NullableStuffInspection.NavigateToNullLiteralArguments)
  }

  private fun assertWarnings(content: String, diagnostics: List<DiagnosticItem>, parameter: Boolean, bounds: Boolean) {
    assertTrue(diagnostics.toString(), diagnostics.none { it.severity == DiagnosticSeverity.ERROR })
    val index = LineIndex.from(content)
    fun warning(marker: String, anchor: String, messageKey: String): DiagnosticItem {
      val markerStart = content.indexOf(marker)
      val relative = marker.indexOf(anchor)
      check(markerStart >= 0 && relative >= 0) { "Missing fixture anchor: $marker / $anchor" }
      val start = markerStart + relative
      return DiagnosticItem(
          message = JavaAnalysisBundle.message(messageKey).replace("<code>", "'").replace("</code>", "'")
              .replace(" #loc", "").replace("#ref", anchor),
          code = "DataFlowIssue",
          range = Range(index.indexToPosition(start), index.indexToPosition(start + anchor.length)),
          source = "java-inspection",
          severity = DiagnosticSeverity.WARNING,
      )
    }
    val expected = buildList {
      if (parameter) add(warning("Object required", "required", "dataflow.method.fails.with.null.argument"))
      if (bounds) add(warning("only[3]", "3", "dataflow.message.array.index.out.of.bounds"))
      add(warning("maybe[0]", "maybe[0]", "dataflow.message.npe.array.access"))
    }
    val warnings = diagnostics.filter { it.code == "DataFlowIssue" }
    assertEquals(expected, warnings)
    assertTrue(warnings.all { it.extra.javaClass == Any::class.java })
    assertEquals(1, diagnostics.count { it.code == "UnusedLabel" })
  }
}
