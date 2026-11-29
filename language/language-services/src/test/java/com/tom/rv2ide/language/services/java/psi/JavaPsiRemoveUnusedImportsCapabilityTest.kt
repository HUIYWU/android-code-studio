package com.tom.rv2ide.language.services.java.psi

import com.tom.rv2ide.app.BaseApplication
import com.tom.rv2ide.language.services.java.diagnostics.JavaDiagnosticsInterop
import com.tom.rv2ide.language.services.java.interop.JavaPsiRemoveUnusedImportsParams
import com.tom.rv2ide.language.services.java.interop.JavaPsiServiceInterop
import com.tom.rv2ide.language.services.java.interop.JavaPsiTextEdit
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
import java.util.concurrent.CancellationException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = BaseApplication::class)
class JavaPsiRemoveUnusedImportsCapabilityTest {
  @Test
  fun officialUnusedImportWarningsGenerateSnapshotBoundEditsThatPreserveComments() {
    withWorkspace {
      val path = fixturePath("app/src/main/java/com/tom/rv2ide/testing/kotlinfixture/app/JavaPsiUnusedImports.java")
      val disk = "package com.tom.rv2ide.testing.kotlinfixture.app;\nclass JavaPsiUnusedImports {}"
      val previousDisk = if (Files.exists(path)) Files.readAllBytes(path) else null
      val unusedImport = "import java.util.Set;"
      val unusedImportLine = "\t$unusedImport  "
      val unusedStatic = "import static java.lang.Integer.MIN_VALUE;"
      val commentedImport = "$unusedStatic // Keep this note"
      val content = listOf(
          "package com.tom.rv2ide.testing.kotlinfixture.app;",
          "",
          "import java.util.List;",
          unusedImportLine,
          "import java.util.AcsMissingImportType;",
          "import static java.lang.Integer.MAX_VALUE;",
          commentedImport,
          "",
          "class JavaPsiUnusedImports {",
          "  List<String> values;",
          "  int bound() { return MAX_VALUE; }",
          "}",
      ).joinToString("\r\n")
      try {
        Files.write(path, disk.toByteArray())
        openDocument(path, content, version = 1, revision = 2901L)
        withRuntime(workspace) { runtime ->
          fun warnings(version: Int, revision: Long) = runAnalysis {
            when (val result = JavaDiagnosticsInterop.diagnostics(path, ICancelChecker.NOOP, version, revision)) {
              is JavaDiagnosticsInterop.Result.Success -> result.diagnostics.filter { it.code == "UNUSED_IMPORT" }
              JavaDiagnosticsInterop.Result.Unavailable -> error("shared Java diagnostics unavailable")
              is JavaDiagnosticsInterop.Result.Failure -> throw result.error
            }
          }
          fun removals(version: Int, revision: Long) = runAnalysis {
            JavaPsiServiceInterop.removeUnusedImports(
                JavaPsiRemoveUnusedImportsParams(path, version, revision, ICancelChecker.NOOP),
            )
          }
          val index = LineIndex.from(content)
          fun rangeOf(text: String): Range {
            val start = content.indexOf(text)
            check(start >= 0) { "Missing $text in fixture" }
            return Range(index.indexToPosition(start), index.indexToPosition(start + text.length))
          }

          runAnalysis { runtime.onFileOpened(path) }
          val initial = warnings(1, 2901L)
          assertEquals(listOf(unusedImport, commentedImport).map { text ->
            DiagnosticItem(
                message = "Unused import '$text'", code = "UNUSED_IMPORT", range = rangeOf(text),
                source = "java-inspection", severity = DiagnosticSeverity.WARNING,
            )
          }, initial)
          assertTrue(initial.all { it.extra.javaClass == Any::class.java })

          val edits = requireNotNull(removals(1, 2901L))
          assertEquals(listOf(unusedStatic, "$unusedImportLine\r\n").map { text ->
            val range = rangeOf(text)
            JavaPsiTextEdit(path.normalize(), 1, 2901L, range.start.line, range.start.column, range.end.line, range.end.column, "")
          }, edits)
          val edited = edits.fold(content) { text, edit ->
            val start = index.lineColumnToIndex(edit.startLine, edit.startColumn)
            val end = index.lineColumnToIndex(edit.endLine, edit.endColumn)
            text.replaceRange(start, end, edit.newText)
          }
          assertEquals(content.replace("$unusedImportLine\r\n", "").replace(unusedStatic, ""), edited)

          changeDocument(path, content, edited, version = 2, revision = 2902L)
          runAnalysis { runtime.onFileContentChanged(path) }
          assertEquals(emptyList<DiagnosticItem>(), warnings(2, 2902L))
          assertEquals(emptyList<JavaPsiTextEdit>(), removals(2, 2902L))
          assertNull(removals(1, 2902L))
          assertNull(removals(2, 2901L))
          assertThrows(CancellationException::class.java) {
            JavaPsiServiceInterop.removeUnusedImports(
                JavaPsiRemoveUnusedImportsParams(path, 2, 2902L, ICancelChecker.CANCELLED),
            )
          }
          assertEquals(disk, Files.readAllBytes(path).decodeToString())
        }
      } finally {
        closeDocument(path)
        if (previousDisk == null) Files.deleteIfExists(path) else Files.write(path, previousDisk)
      }
    }
  }
}
