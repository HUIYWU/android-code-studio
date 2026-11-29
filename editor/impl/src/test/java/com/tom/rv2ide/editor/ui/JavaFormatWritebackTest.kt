package com.tom.rv2ide.editor.ui

import com.tom.rv2ide.lsp.models.CodeFormatResult
import com.tom.rv2ide.lsp.models.IndexedTextEdit
import io.github.rosemoe.sora.text.Content
import io.github.rosemoe.sora.text.ContentListener
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [28])
class JavaFormatWritebackTest {
  @Test
  fun appliesOriginalOffsetsInReverseAsOneUndo() {
    val source = "class Sample {\r\n    int first=1;\r\n    int second  =  2;\r\n}\r\n"
    val content = Content(source)
    val first = source.indexOf("=1")
    val second = source.indexOf("  =  2")
    val plan = planJavaFormatEdits(
        source,
        indexed(IndexedTextEdit(first, first + 2, " = 1"), IndexedTextEdit(second, second + 6, " = 2")),
    )
    assertEquals(listOf(second, first), plan.edits.map { it.start })

    val counter = MutationCounter()
    content.addContentListener(counter)
    applyJavaFormatEdits(content, plan)
    assertEquals(1, counter.replacements)

    assertEquals("class Sample {\r\n    int first = 1;\r\n    int second = 2;\r\n}\r\n", content.toString())
    content.undo()
    assertEquals(source, content.toString())
    assertFalse(content.canUndo())
  }

  @Test
  fun rejectsStaleEditorAndNativeDocumentStamps() {
    val file = File("Sample.java")
    val content = Content("class Sample {}")
    val stamp = JavaFormatStamp(file, content, 3, 7L)

    assertTrue(stamp.matches(file, content, 3, 7L))
    assertFalse(stamp.matches(File("Other.java"), content, 3, 7L))
    assertFalse(stamp.matches(file, Content(content.toString()), 3, 7L))
    assertFalse(stamp.matches(file, content, 4, 7L))
    assertFalse(stamp.matches(file, content, 3, 8L))

    content.replace(6, 12, "Before")
    assertFalse(stamp.matches(file, content, 3, 7L))
  }

  @Test
  fun ignoresIdenticalEdits() {
    val source = "class Sample {}"

    assertTrue(collectJavaFormatEdits(source, CodeFormatResult.NONE).isEmpty())
    assertTrue(collectJavaFormatEdits(source, indexed(IndexedTextEdit(0, source.length, source))).isEmpty())
  }

  @Test
  fun rejectsOverlappingEditsAndSplitCrlfBeforeWriteback() {
    assertThrows(IllegalArgumentException::class.java) {
      collectJavaFormatEdits("abcdef", indexed(IndexedTextEdit(1, 4, "x"), IndexedTextEdit(3, 5, "y")))
    }
    assertThrows(IllegalArgumentException::class.java) {
      collectJavaFormatEdits("a\r\nb", indexed(IndexedTextEdit(2, 2, " ")))
    }
  }

  @Test
  fun coalescesDenseEditsAndReducesCallbacksWithOneUndo() {
    val middle = "// ${"x".repeat(80)}\r\n"
    val source = "int value=1+2*3;\r\n${middle}int other=4;\r\n"
    val offsets = listOf(source.indexOf('='), source.indexOf('+'), source.indexOf('*'), source.lastIndexOf('='))
    val plan = planJavaFormatEdits(source, indexed(*offsets.map { IndexedTextEdit(it, it, " ") }.toTypedArray()))
    val content = Content(source)
    val counter = MutationCounter()
    content.addContentListener(counter)
    val expected = "int value =1 +2 *3;\r\n${middle}int other =4;\r\n"

    applyJavaFormatEdits(content, plan)
    assertEquals(2, counter.replacements)
    assertEquals(expected, content.toString())
    assertEquals(3, counter.events)

    content.undo()
    assertEquals(source, content.toString())
    assertEquals(6, counter.events)
    assertFalse(content.canUndo())
    content.redo()
    assertEquals(expected, content.toString())
  }

  @Test
  fun keepsLiveSelectionEndpointsWithMergedAndOriginalEdits() {
    val source = "abc+def+ghi+jkl"
    val offsets = listOf(3, 7, 11)
    val plan = planJavaFormatEdits(source, indexed(*offsets.map { IndexedTextEdit(it, it, " ") }.toTypedArray()))
    assertEquals(1, plan.merges.size)

    val selections = listOf(Triple(7, 13, 3), Triple(1, 7, 3), Triple(3, 3, 3), Triple(11, 11, 3), Triple(1, 13, 1))
    for ((left, right, replacements) in selections) {
      val content = Content(source)
      val counter = MutationCounter()
      content.addContentListener(counter)
      val cursor = content.cursor
      cursor.setLeft(0, left)
      cursor.setRight(0, right)

      applyJavaFormatEdits(content, plan)
      assertEquals(replacements, counter.replacements)
      assertEquals("abc +def +ghi +jkl", content.toString())
      assertEquals(left + offsets.count { it <= left }, cursor.left)
      assertEquals(right + offsets.count { it <= right }, cursor.right)

      val restored = requireNotNull(content.undo())
      assertEquals(source, content.toString())
      assertEquals(left, restored.start.index)
      assertEquals(right, restored.end.index)
      assertFalse(content.canUndo())
    }
  }

  @Test
  fun skipsEqualCostAndWholeDocumentMerges() {
    assertTrue(planJavaFormatEdits("a+b", indexed(IndexedTextEdit(1, 1, " "), IndexedTextEdit(2, 2, " "))).merges.isEmpty())
    assertTrue(planJavaFormatEdits(" a ", indexed(IndexedTextEdit(0, 1, "  "), IndexedTextEdit(2, 3, "  "))).merges.isEmpty())
  }

  @Test
  fun boundsMergedSourceAndReplacementLengths() {
    val deletions = (1..10).map { IndexedTextEdit(it * 60, it * 60 + 6, "") }
    val merge = planJavaFormatEdits(" ".repeat(640), indexed(*deletions.toTypedArray())).merges.single()
    assertEquals(9, merge.afterLast - merge.first)
    assertEquals(486, merge.replacement.end - merge.replacement.start)

    val text = " ".repeat(200)
    val insertions = (1..4).map { IndexedTextEdit(it, it, text) }
    assertTrue(planJavaFormatEdits("abcde", indexed(*insertions.toTypedArray())).merges.isEmpty())
  }

  private class MutationCounter : ContentListener {
    var events = 0
    var replacements = 0

    override fun beforeReplace(content: Content) {
      replacements++
    }

    override fun afterInsert(
        content: Content, startLine: Int, startColumn: Int, endLine: Int, endColumn: Int, insertedContent: CharSequence,
    ) {
      events++
    }

    override fun afterDelete(
        content: Content, startLine: Int, startColumn: Int, endLine: Int, endColumn: Int, deletedContent: CharSequence,
    ) {
      events++
    }
  }

  private fun indexed(vararg edits: IndexedTextEdit): CodeFormatResult =
      CodeFormatResult(isIndexed = true, indexedTextEdits = edits.toMutableList())
}
