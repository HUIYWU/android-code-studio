package com.tom.rv2ide.language.services.java.psi

import com.siyeh.InspectionGadgetsBundle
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
import org.jetbrains.kotlin.com.intellij.codeInspection.dataFlow.rangeSet.LongRangeSet
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = BaseApplication::class)
class JavaPsiShiftOutOfRangeInspectionCapabilityTest {
  @Test
  fun publishesShiftOperatorsOnlyWhenTheDistanceRangeIsDisjoint() {
    withWorkspace {
      val path = fixturePath("app/src/main/java/com/tom/rv2ide/testing/kotlinfixture/app/AcsShiftRange.java")
      val pkg = "package com.tom.rv2ide.testing.kotlinfixture.app;"
      val disk = "$pkg class AcsShiftRange {}"
      val previous = if (Files.exists(path)) Files.readAllBytes(path) else null
      val content = """
          $pkg
          class AcsShiftRange {
            int tooLarge(int bits) { return bits << 32; }
            long tooLargeLong(long wide) { return wide >>> 64; }
            int negative(byte small) { return small >> -1; }
            int constrained(int bits, int distance) {
              if (distance < 32 || distance > 33) return 0;
              return bits << distance;
            }
            int validInt(int bits) { return bits >>> 31; }
            long validLong(long wide) { return wide << 63; }
            int unconstrained(int bits, int distance) { return bits >> distance; }
            @SuppressWarnings("ShiftOutOfRange") int quiet(int bits) { return bits << 40; }
            void keepOtherDiagnostic() { stableLabel: {} }
          }
      """.trimIndent()
      val edited = content.replace("bits << 32;", "bits << 31;")
          .replace("wide >>> 64;", "wide >>> 63;")
          .replace("small >> -1;", "small >> 0;")
          .replace("distance < 32", "distance < 31")
      try {
        Files.write(path, disk.toByteArray())
        openDocument(path, content, version = 1, revision = 4101L)
        withRuntime(workspace) { runtime ->
          fun query(version: Int, revision: Long) = runAnalysis {
            JavaDiagnosticsInterop.diagnostics(path, ICancelChecker.NOOP, version, revision)
          }
          runAnalysis { runtime.onFileOpened(path) }
          assertSnapshot(query(1, 4101L), listOf(
              warning(content, "bits << 32", "<<", "too.large", 32L),
              warning(content, "wide >>> 64", ">>>", "too.large", 64L),
              warning(content, "small >> -1", ">>", "negative", -1L),
              warning(content, "bits << distance", "<<", "out.of.bounds", LongRangeSet.range(32, 33).toString()),
          ))
          changeDocument(path, content, edited, version = 2, revision = 4102L)
          runAnalysis { runtime.onFileContentChanged(path) }
          assertSnapshot(query(2, 4102L), emptyList())
          assertEquals(JavaDiagnosticsInterop.Result.Unavailable, query(1, 4101L))
          assertEquals(disk, Files.readAllBytes(path).decodeToString())
        }
      } finally {
        closeDocument(path)
        if (previous == null) Files.deleteIfExists(path) else Files.write(path, previous)
      }
    }
  }

  private fun warning(content: String, expression: String, operator: String, suffix: String, value: Any): DiagnosticItem {
    val start = content.indexOf(expression)
    val relative = expression.indexOf(operator)
    check(start >= 0 && relative >= 0)
    val index = LineIndex.from(content)
    return DiagnosticItem(
        message = InspectionGadgetsBundle.message("shift.operation.by.inappropriate.constant.problem.descriptor.$suffix", value)
            .replace("<code>#ref</code>", "'$operator'").replace(" #loc", "").replace("#loc", ""),
        code = "ShiftOutOfRange",
        range = Range(index.indexToPosition(start + relative), index.indexToPosition(start + relative + operator.length)),
        source = "java-inspection",
        severity = DiagnosticSeverity.WARNING,
    )
  }

  private fun assertSnapshot(result: JavaDiagnosticsInterop.Result, expected: List<DiagnosticItem>) {
    val diagnostics = when (result) {
      is JavaDiagnosticsInterop.Result.Success -> result.diagnostics
      is JavaDiagnosticsInterop.Result.Failure -> throw result.error
      JavaDiagnosticsInterop.Result.Unavailable -> error("shared Java diagnostics unavailable")
    }
    assertTrue(diagnostics.toString(), diagnostics.none { it.severity == DiagnosticSeverity.ERROR })
    val warnings = diagnostics.filter { it.code == "ShiftOutOfRange" }
    assertEquals(expected, warnings)
    assertTrue(warnings.all { it.extra.javaClass == Any::class.java })
    assertEquals(1, diagnostics.count { it.code == "UnusedLabel" })
  }
}
