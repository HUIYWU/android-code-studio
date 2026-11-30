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
class JavaPsiLossyConversionCompoundAssignmentCapabilityTest {
  @Test
  fun publishesOfficialLossyConversionWarningsAcrossEdits() {
    withWorkspace {
      val path = fixturePath(
          "app/src/main/java/com/tom/rv2ide/testing/kotlinfixture/app/JavaPsiLossyConversionCompoundAssignment.java",
      )
      val disk = "package com.tom.rv2ide.testing.kotlinfixture.app;\nclass JavaPsiLossyConversionCompoundAssignment {}"
      val previousDisk = if (Files.exists(path)) Files.readAllBytes(path) else null
      val content = """
          package com.tom.rv2ide.testing.kotlinfixture.app;

          class JavaPsiLossyConversionCompoundAssignment {
            int addFraction(int total) {
              total += 0.5;
              return total;
            }

            int applyMask(int flags, long mask) {
              flags &= mask;
              return flags;
            }

            int addCompatible(int total, short increment) {
              total += increment;
              return total;
            }

            int shift(int bits, long distance) {
              bits <<= distance;
              return bits;
            }

            String concatenate(String text, int suffix) {
              text += suffix;
              return text;
            }

            @SuppressWarnings("lossy-conversions")
            long suppressedByAnnotation(long total, double fraction) {
              total += fraction;
              return total;
            }

            int suppressedByComment(int total, long increment) {
              //noinspection lossy-conversions
              total += increment;
              return total;
            }

            boolean keepMaskWarning(int flags) { return (flags & 0x0F) == 0x10; }
          }
      """.trimIndent()
      try {
        Files.write(path, disk.toByteArray())
        openDocument(path, content, version = 1, revision = 3501L)
        withRuntime(workspace) { runtime ->
          fun diagnostics(version: Int, revision: Long) = runAnalysis {
            JavaDiagnosticsInterop.diagnostics(path, ICancelChecker.NOOP, version, revision)
          }

          runAnalysis { runtime.onFileOpened(path) }
          assertWarnings(content, diagnostics(1, 3501L), warnFraction = true)

          val edited = content.replace("total += 0.5;", "total += (int) 0.5;")
          changeDocument(path, content, edited, version = 2, revision = 3502L)
          runAnalysis { runtime.onFileContentChanged(path) }
          assertWarnings(edited, diagnostics(2, 3502L), warnFraction = false)
          assertEquals(JavaDiagnosticsInterop.Result.Unavailable, diagnostics(1, 3501L))
          assertEquals(disk, Files.readAllBytes(path).decodeToString())
        }
      } finally {
        closeDocument(path)
        if (previousDisk == null) Files.deleteIfExists(path) else Files.write(path, previousDisk)
      }
    }
  }

  private fun assertWarnings(content: String, result: JavaDiagnosticsInterop.Result, warnFraction: Boolean) {
    val diagnostics = when (result) {
      is JavaDiagnosticsInterop.Result.Success -> result.diagnostics
      JavaDiagnosticsInterop.Result.Unavailable -> error("shared Java diagnostics unavailable")
      is JavaDiagnosticsInterop.Result.Failure -> throw result.error
    }
    assertEquals(emptyList<DiagnosticItem>(), diagnostics.filter { it.severity == DiagnosticSeverity.ERROR })
    val code = "LossyConversionCompoundAssignment"
    val warnings = diagnostics.filter { it.code == code || it.code == "IncompatibleMask" }
    val index = LineIndex.from(content)
    fun warning(code: String, message: String, prefix: String, text: String): DiagnosticItem {
      val match = content.indexOf(prefix + text)
      check(match >= 0) { "Missing $prefix$text in fixture" }
      val start = match + prefix.length
      return DiagnosticItem(
          message = message,
          code = code,
          range = Range(index.indexToPosition(start), index.indexToPosition(start + text.length)),
          source = "java-inspection",
          severity = DiagnosticSeverity.WARNING,
      )
    }

    fun lossyWarning(sourceType: String, prefix: String, text: String) = warning(
        code,
        InspectionGadgetsBundle.message("inspection.lossy.conversion.compound.assignment.display.name", sourceType, "int"),
        prefix,
        text,
    )

    val comparison = "(flags & 0x0F) == 0x10"
    val maskMessage = InspectionGadgetsBundle.message("incompatible.mask.operation.problem.descriptor.always.false")
        .replace("<code>#ref</code>", "'$comparison'").replace(" #loc", "")
    val expected = buildList {
      if (warnFraction) add(lossyWarning("double", "total += ", "0.5"))
      add(lossyWarning("long", "flags &= ", "mask"))
      add(warning("IncompatibleMask", maskMessage, "return ", comparison))
    }
    assertEquals(expected, warnings)
    assertTrue(warnings.all { it.extra.javaClass == Any::class.java })
  }
}
