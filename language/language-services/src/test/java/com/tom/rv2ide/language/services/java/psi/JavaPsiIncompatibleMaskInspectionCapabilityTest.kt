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
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = BaseApplication::class)
class JavaPsiIncompatibleMaskInspectionCapabilityTest {
  @Test
  fun publishesOfficialMaskWarningsAcrossConstantEdits() {
    withWorkspace {
      val path = fixturePath(
          "app/src/main/java/com/tom/rv2ide/testing/kotlinfixture/app/JavaPsiIncompatibleMaskInspection.java",
      )
      val disk = "package com.tom.rv2ide.testing.kotlinfixture.app;\nclass JavaPsiIncompatibleMaskInspection {}"
      val previousDisk = if (Files.exists(path)) Files.readAllBytes(path) else null
      val falseComparison = "(flags & LOW_BITS) == 0x10"
      val trueComparison = "0 != (0x10 | flags)"
      val content = """
          package com.tom.rv2ide.testing.kotlinfixture.app;

          class JavaPsiIncompatibleMaskInspection {
            static final int LOW_BITS = 0x0F;

            boolean impossibleAnd(int flags) { return $falseComparison; }
            boolean certainOr(int flags) { return $trueComparison; }
            boolean compatibleAnd(int flags) { return (flags & LOW_BITS) == 0x08; }
            boolean compatibleOr(int flags) { return 0x18 != (0x10 | flags); }
            boolean variableMask(int flags, int mask) { return (flags & mask) == 0x40; }

            @SuppressWarnings("IncompatibleBitwiseMaskOperation")
            boolean suppressedByAnnotation(int flags) { return (flags & LOW_BITS) == 0x20; }

            boolean suppressedByComment(int flags) {
              //noinspection IncompatibleBitwiseMaskOperation
              return (flags & LOW_BITS) == 0x40;
            }

            void keepOtherDiagnostic(int flags) {
              stableLabel: {
                if (flags == 0) return;
              }
            }
          }
      """.trimIndent()
      try {
        Files.write(path, disk.toByteArray())
        openDocument(path, content, version = 1, revision = 3401L)
        withRuntime(workspace) { runtime ->
          fun diagnostics(version: Int, revision: Long) = runAnalysis {
            JavaDiagnosticsInterop.diagnostics(path, ICancelChecker.NOOP, version, revision)
          }

          runAnalysis { runtime.onFileOpened(path) }
          assertWarnings(content, diagnostics(1, 3401L), falseComparison to false, trueComparison to true)

          val edited = content.replace("LOW_BITS = 0x0F;", "LOW_BITS = 0x1F;")
          changeDocument(path, content, edited, version = 2, revision = 3402L)
          runAnalysis { runtime.onFileContentChanged(path) }
          assertWarnings(edited, diagnostics(2, 3402L), trueComparison to true)
          assertEquals(JavaDiagnosticsInterop.Result.Unavailable, diagnostics(1, 3401L))
          assertEquals(disk, Files.readAllBytes(path).decodeToString())
        }
      } finally {
        closeDocument(path)
        if (previousDisk == null) Files.deleteIfExists(path) else Files.write(path, previousDisk)
      }
    }
  }

  private fun assertWarnings(
      content: String,
      result: JavaDiagnosticsInterop.Result,
      vararg masks: Pair<String, Boolean>,
  ) {
    val diagnostics = when (result) {
      is JavaDiagnosticsInterop.Result.Success -> result.diagnostics
      JavaDiagnosticsInterop.Result.Unavailable -> error("shared Java diagnostics unavailable")
      is JavaDiagnosticsInterop.Result.Failure -> throw result.error
    }
    assertEquals(emptyList<DiagnosticItem>(), diagnostics.filter { it.severity == DiagnosticSeverity.ERROR })
    val warnings = diagnostics.filter { it.code == "IncompatibleMask" || it.code == "UnusedLabel" }
    val index = LineIndex.from(content)
    fun warning(code: String, text: String, messageKey: String): DiagnosticItem {
      val start = content.indexOf(text)
      check(start >= 0) { "Missing $text in fixture" }
      return DiagnosticItem(
          message = InspectionGadgetsBundle.message(messageKey)
              .replace("<code>#ref</code>", "'$text'").replace(" #loc", ""),
          code = code,
          range = Range(index.indexToPosition(start), index.indexToPosition(start + text.length)),
          source = "java-inspection",
          severity = DiagnosticSeverity.WARNING,
      )
    }

    val expected = masks.map { (text, value) ->
      warning("IncompatibleMask", text, "incompatible.mask.operation.problem.descriptor.always.$value")
    } + warning("UnusedLabel", "stableLabel", "unused.label.problem.descriptor")
    assertEquals(expected, warnings)
    assertTrue(warnings.all { it.extra.javaClass == Any::class.java })
  }
}
