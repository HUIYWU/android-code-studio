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
class JavaPsiUnusedLabelInspectionCapabilityTest {
  @Test
  fun publishesOfficialUnusedLabelWarningsAcrossEdits() {
    withWorkspace {
      val path = fixturePath(
          "app/src/main/java/com/tom/rv2ide/testing/kotlinfixture/app/JavaPsiUnusedLabelInspection.java",
      )
      val disk = "package com.tom.rv2ide.testing.kotlinfixture.app;\nclass JavaPsiUnusedLabelInspection {}"
      val previousDisk = if (Files.exists(path)) Files.readAllBytes(path) else null
      val content = """
          package com.tom.rv2ide.testing.kotlinfixture.app;

          class JavaPsiUnusedLabelInspection {
            void check(int count) {
              spareLoop:
              for (int i = 0; i < count; i++) {
                if (i == 0) break;
              }
              outer: {
                inner: {
                  if (count == 0) break inner;
                  if (count == 1) return;
                }
              }
              repeat:
              for (int i = 0; i < count; i++) {
                for (int j = 0; j < i; j++) {
                  if (j == 0) continue repeat;
                }
              }
            }

            @SuppressWarnings("UnusedLabel")
            void suppressedByAnnotation(boolean stop) {
              annotationLabel: {
                if (stop) return;
              }
            }

            void suppressedByComment(boolean stop) {
              //noinspection UnusedLabel
              commentLabel: {
                if (stop) return;
              }
            }
          }
      """.trimIndent()
      try {
        Files.write(path, disk.toByteArray())
        openDocument(path, content, version = 1, revision = 3101L)
        withRuntime(workspace) { runtime ->
          fun diagnostics(version: Int, revision: Long) = runAnalysis {
            JavaDiagnosticsInterop.diagnostics(path, ICancelChecker.NOOP, version, revision)
          }
          fun assertWarnings(source: String, version: Int, revision: Long, vararg labels: String) {
            val items = when (val result = diagnostics(version, revision)) {
              is JavaDiagnosticsInterop.Result.Success -> result.diagnostics
              JavaDiagnosticsInterop.Result.Unavailable -> error("shared Java diagnostics unavailable")
              is JavaDiagnosticsInterop.Result.Failure -> throw result.error
            }
            assertEquals(emptyList<DiagnosticItem>(), items.filter { it.severity == DiagnosticSeverity.ERROR })
            val warnings = items.filter { it.code == "UnusedLabel" }
            val index = LineIndex.from(source)
            val template = InspectionGadgetsBundle.message("unused.label.problem.descriptor")
            val expected = labels.map { label ->
              val start = source.indexOf("$label:")
              check(start >= 0) { "Missing label $label in fixture" }
              DiagnosticItem(
                  message = template.replace("<code>#ref</code>", "'$label'").replace(" #loc", ""),
                  code = "UnusedLabel",
                  range = Range(index.indexToPosition(start), index.indexToPosition(start + label.length)),
                  source = "java-inspection",
                  severity = DiagnosticSeverity.WARNING,
              )
            }
            assertEquals(expected, warnings)
            assertTrue(warnings.all { it.extra.javaClass == Any::class.java })
          }

          runAnalysis { runtime.onFileOpened(path) }
          assertWarnings(content, 1, 3101L, "spareLoop", "outer")

          val edited = content.replace("if (i == 0) break;", "if (i == 0) break spareLoop;")
              .replace("if (count == 1) return;", "if (count == 1) break outer;")
              .replace("continue repeat;", "continue;")
          changeDocument(path, content, edited, version = 2, revision = 3102L)
          runAnalysis { runtime.onFileContentChanged(path) }
          assertWarnings(edited, 2, 3102L, "repeat")
          assertEquals(JavaDiagnosticsInterop.Result.Unavailable, diagnostics(1, 3101L))
          assertEquals(disk, Files.readAllBytes(path).decodeToString())
        }
      } finally {
        closeDocument(path)
        if (previousDisk == null) Files.deleteIfExists(path) else Files.write(path, previousDisk)
      }
    }
  }
}
