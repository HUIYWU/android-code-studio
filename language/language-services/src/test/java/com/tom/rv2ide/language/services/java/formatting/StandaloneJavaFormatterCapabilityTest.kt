package com.tom.rv2ide.language.services.java.formatting

import com.tom.rv2ide.app.BaseApplication
import com.tom.rv2ide.language.services.kotlin.backend.analysis.KotlinAnalysisTestSupport
import com.tom.rv2ide.lsp.models.CodeFormatResult
import com.tom.rv2ide.lsp.models.FormatCodeParams
import com.tom.rv2ide.lsp.models.IndexedTextEdit
import com.tom.rv2ide.models.Position
import com.tom.rv2ide.models.Range
import org.jetbrains.kotlin.com.intellij.openapi.util.TextRange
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
class StandaloneJavaFormatterCapabilityTest {
  @Test
  fun formatsJavaClassAndChainedCallsIdempotently() = withFormatter { formatter ->
    val source = "class Sample{String value(String text,int start){return text.trim().substring(start);}}"
    val expected = """
        class Sample {
            String value(String text, int start) {
                return text.trim().substring(start);
            }
        }
    """.trimIndent()

    val formatted = formatter.format(source)
    assertEquals(expected, formatted)
    assertSame(formatted, formatter.format(formatted))
  }

  @Test
  fun returnsLocalEditsForTheEditorWholeDocumentRange() = withFormatter { formatter ->
    val source = "class Sample{int sum(int a,int b){return a+b;}}"
    val formatted = formatter.format(source)
    val range = Range(Position(0, 0, 0), Position(0, source.length, source.length))
    val result = formatter.formatEdits(FormatCodeParams(source, range))
    assertTrue(result.isIndexed)
    assertTrue(result.edits.isEmpty())
    assertTrue(result.indexedTextEdits.size > 1)
    val applied = StringBuilder(source)
    for (edit in result.indexedTextEdits.asReversed()) applied.replace(edit.start, edit.end, edit.newText.toString())
    assertEquals(formatted, applied.toString())
    assertSame(CodeFormatResult.NONE, formatter.formatEdits(FormatCodeParams(formatted)))
  }

  @Test
  fun formatsSelectionUsingOriginalOffsetsForCrlfAndCr() = withFormatter { formatter ->
    val lines = listOf(
        "class Sample {",
        "    int before  =  1;",
        "    int selected=2;",
        "    int after  =  3;",
        "}",
        "",
    )
    for (separator in listOf("\r\n", "\r")) {
      val source = lines.joinToString(separator)
      val start = source.indexOf("    int selected")
      val end = source.indexOf(separator, start)
      assertEquals(source.replace("selected=2", "selected = 2"), formatter.format(source, TextRange(start, end)))
      val selection = Range(Position(2, 0, start), Position(2, end - start, end))
      val result = formatter.formatEdits(FormatCodeParams(source, selection))
      val equals = source.indexOf("=2", start)
      assertTrue(result.isIndexed)
      assertEquals(
          listOf(IndexedTextEdit(equals, equals, " "), IndexedTextEdit(equals + 1, equals + 1, " ")),
          result.indexedTextEdits,
      )
    }
  }

  @Test
  fun keepsCrlfAndRelativeTextBlockIndentation() = withFormatter { formatter ->
    val delimiter = "\"\"\""
    val source = listOf(
        "class Sample{",
        "    String value(){",
        "        return $delimiter",
        "          alpha",
        "            beta",
        "          $delimiter;",
        "    }",
        "}",
    ).joinToString("\r\n")

    val formatted = formatter.format(source)
    assertTrue(formatted.startsWith("class Sample {\r\n    String value() {\r\n        return $delimiter\r\n"))
    assertTrue(formatted.replace("\r\n", "").none { it == '\r' || it == '\n' })
    val blockLines = formatted.substringAfter("$delimiter\r\n").substringBefore("$delimiter;").split("\r\n")
    val closingIndent = blockLines.last()
    assertEquals(listOf("${closingIndent}alpha", "${closingIndent}  beta", closingIndent), blockLines)
    assertSame(formatted, formatter.format(formatted))
  }

  @Test
  fun respectsOfficialFormatterTags() = withFormatter { formatter ->
    val source = """
        class Sample {
            // @formatter:off
            int untouched  =  1;
            // @formatter:on
            int formatted=2;
        }
    """.trimIndent()

    val formatted = formatter.format(source)
    assertEquals(source.replace("formatted=2", "formatted = 2"), formatted)
  }

  @Test
  fun ordersGoogleImportsWithoutDeduplicatingOrChangingLineSeparators() = withFormatter { formatter ->
    val imports = listOf(
        "import example.Z;",
        "import static example.A.run;",
        "import example.A;",
        "import static example.A.*;",
        "import example.A;",
    )
    val sorted = listOf(imports[3], imports[1], "", imports[2], imports[4], imports[0])
    for (separator in listOf("\n", "\r\n", "\r")) {
      val header = "package example;$separator$separator"
      val suffix = "$separator${separator}class Sample{int x=1;}"
      val before = imports.joinToString(separator)
      val after = sorted.joinToString(separator)
      val source = header + before + suffix
      val edit = formatter.organizeImports(source, googleOrder = true)
      assertEquals(IndexedTextEdit(header.length, header.length + before.length, after), edit)
      assertNull(formatter.organizeImports(header + after + suffix, googleOrder = true))
    }
  }

  @Test
  fun ordersAospImportGroups() = withFormatter { formatter ->
    val source = """
        import java.util.List;
        import com.example.Item;
        import android.view.View;
        import javax.xml.XMLConstants;
        import org.example.Item;
        import com.android.util.Util;
        import androidx.annotation.Nullable;
        import static java.lang.Math.abs;

        class Sample {}
    """.trimIndent()
    val expected = """
        import static java.lang.Math.abs;

        import android.view.View;

        import androidx.annotation.Nullable;

        import com.android.util.Util;

        import com.example.Item;

        import org.example.Item;

        import java.util.List;

        import javax.xml.XMLConstants;

        class Sample {}
    """.trimIndent()
    val edit = requireNotNull(formatter.organizeImports(source, googleOrder = false))
    assertEquals(expected, source.replaceRange(edit.start, edit.end, edit.newText))
    assertNull(formatter.organizeImports(expected, googleOrder = false))
  }

  @Test
  fun keepsTrailingAndStandaloneImportCommentsAndSameLineClass() = withFormatter { formatter ->
    val source = """
        import z.Last; /* stays with Last */
        import a.First;

        // Other imports

        import z.Other; // stays with Other
        import a.Other; class Sample{}
    """.trimIndent()
    val expected = """
        import a.First;
        import z.Last; /* stays with Last */

        // Other imports

        import a.Other;
        import z.Other; // stays with Other
         class Sample{}
    """.trimIndent()
    val edit = requireNotNull(formatter.organizeImports(source, googleOrder = true))
    assertEquals(expected, source.replaceRange(edit.start, edit.end, edit.newText))
    assertNull(formatter.organizeImports(expected, googleOrder = true))
    assertNull(formatter.organizeImports(source.replace("import a.First;", "import a.First"), googleOrder = true))
  }

  private fun withFormatter(action: (StandaloneJavaFormatter) -> Unit) {
    KotlinAnalysisTestSupport.prepareAnalysisPaths()
    KotlinAnalysisTestSupport.runAnalysis {
      StandaloneJavaFormatter(KotlinAnalysisTestSupport.analysisApiJar()).use(action)
    }
  }
}