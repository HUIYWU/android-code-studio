package com.tom.rv2ide.language.services.java.psi

import com.tom.rv2ide.app.BaseApplication
import com.tom.rv2ide.language.services.java.diagnostics.JavaDiagnosticsInterop
import com.tom.rv2ide.language.services.kotlin.backend.analysis.KotlinAnalysisTestSupport.fixturePath
import com.tom.rv2ide.language.services.kotlin.backend.analysis.KotlinAnalysisTestSupport.runAnalysis
import com.tom.rv2ide.language.services.kotlin.backend.analysis.KotlinAnalysisTestSupport.withRuntime
import com.tom.rv2ide.language.services.kotlin.backend.analysis.KotlinAnalysisTestSupport.withWorkspace
import com.tom.rv2ide.lsp.models.DiagnosticItem
import com.tom.rv2ide.lsp.models.DiagnosticSeverity
import com.tom.rv2ide.lsp.models.LineIndex
import com.tom.rv2ide.models.Range
import com.tom.rv2ide.progress.ICancelChecker
import java.nio.file.Files
import org.jetbrains.kotlin.com.intellij.java.JavaBundle
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = BaseApplication::class)
class JavaPsiUnusedReturnValueInspectionCapabilityTest {
  @Test
  fun reportsDiscardedResultUntilAnUnsavedKotlinCallerUsesIt() = withWorkspace {
    val pkg = "com.tom.rv2ide.testing.kotlinfixture.app"
    val dir = "app/src/main/java/${pkg.replace('.', '/')}"
    val target = fixturePath("$dir/AcsUnusedReturnValueDiagnostic.java")
    val caller = fixturePath("$dir/AcsUnusedReturnValueCaller.kt")
    val previous = listOf(target, caller).associateWith { if (Files.exists(it)) Files.readAllBytes(it) else null }
    val methodName = "acsDiscardedResult"
    val javaText = """
        package $pkg;
        public class AcsUnusedReturnValueDiagnostic {
          int $methodName(int value) { return value; }
          int $methodName(boolean flag) { return flag ? 1 : 0; }
          @SuppressWarnings("UnusedReturnValue")
          int acsSuppressedResult() { return 3; }
          int acsUncalledResult() { return 4; }
          int useFromJava() {
            $methodName(1);
            acsSuppressedResult();
            return $methodName(true);
          }
          void keepOtherDiagnostic() { stableLabel: {} }
        }
    """.trimIndent()
    val kotlinPrefix = "package $pkg\nfun acsReadResult(target: AcsUnusedReturnValueDiagnostic): Int = target.$methodName"
    val kotlinDisk = "$kotlinPrefix(true)\n"
    val kotlinUsed = "$kotlinPrefix(2)\n"
    try {
      Files.write(target, javaText.toByteArray())
      Files.write(caller, kotlinDisk.toByteArray())
      openDocument(target, javaText, version = 1, revision = 4121L)
      withRuntime(workspace) { runtime ->
        val start = javaText.indexOf("$methodName(int")
        val index = LineIndex.from(javaText)
        val warning = DiagnosticItem(
            message = JavaBundle.message("inspection.unused.return.value.problem.descriptor"),
            code = "UnusedReturnValue",
            range = Range(index.indexToPosition(start), index.indexToPosition(start + methodName.length)),
            source = "java-inspection",
            severity = DiagnosticSeverity.WARNING,
        )
        fun verify(expected: List<DiagnosticItem>) {
          val result = runAnalysis { JavaDiagnosticsInterop.diagnostics(target, ICancelChecker.NOOP, 1, 4121L) }
          val diagnostics = when (result) {
            is JavaDiagnosticsInterop.Result.Success -> result.diagnostics
            is JavaDiagnosticsInterop.Result.Failure -> throw result.error
            JavaDiagnosticsInterop.Result.Unavailable -> error("shared Java diagnostics unavailable")
          }
          assertTrue(diagnostics.toString(), diagnostics.none { it.severity == DiagnosticSeverity.ERROR })
          val warnings = diagnostics.filter { it.code == "UnusedReturnValue" }
          assertEquals(expected, warnings)
          assertTrue(warnings.all { it.extra.javaClass == Any::class.java })
          assertEquals(1, diagnostics.count { it.code == "UnusedLabel" })
        }
        runAnalysis { runtime.onFileOpened(target) }
        verify(listOf(warning))
        openDocument(caller, kotlinUsed, version = 1, revision = 4122L)
        try {
          runAnalysis { runtime.onFileOpened(caller) }
          verify(emptyList())
        } finally {
          closeDocument(caller)
          runAnalysis { runtime.onFileClosed(caller) }
        }
        verify(listOf(warning))
        assertEquals(javaText, Files.readAllBytes(target).decodeToString())
        assertEquals(kotlinDisk, Files.readAllBytes(caller).decodeToString())
      }
    } finally {
      closeDocument(target)
      for ((path, bytes) in previous) {
        if (bytes == null) Files.deleteIfExists(path) else Files.write(path, bytes)
      }
    }
  }
}
