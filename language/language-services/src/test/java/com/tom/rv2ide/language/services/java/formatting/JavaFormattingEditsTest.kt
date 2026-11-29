package com.tom.rv2ide.language.services.java.formatting

import com.tom.rv2ide.lsp.models.IndexedTextEdit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class JavaFormattingEditsTest {
  @Test
  fun retainsWholeCrlfPairsAndUnchangedIndentation() {
    assertEquals(
        listOf(IndexedTextEdit(3, 3, "\r\n")),
        collectJavaWhitespaceEdits("a\r\n    b", "a\r\n\r\n    b"),
    )
    assertEquals(
        listOf(IndexedTextEdit(3, 5, "")),
        collectJavaWhitespaceEdits("a\r\n\r\n    b", "a\r\n    b"),
    )
  }

  @Test
  fun emitsOnlyTheChangedWhitespaceBetweenNonWhitespaceCharacters() {
    val source = "a  b\u000cc"
    assertEquals(
        listOf(IndexedTextEdit(2, 3, ""), IndexedTextEdit(4, 5, "\t")),
        collectJavaWhitespaceEdits(source, "a b\tc"),
    )
  }

  @Test
  fun rejectsNonWhitespaceChangesRatherThanReturningAnEdit() {
    assertThrows(IllegalStateException::class.java) {
      collectJavaWhitespaceEdits("int value=1;", "int value = 2;")
    }
  }
}