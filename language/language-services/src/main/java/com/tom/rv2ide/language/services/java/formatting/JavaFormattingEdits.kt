package com.tom.rv2ide.language.services.java.formatting

import com.tom.rv2ide.lsp.models.IndexedTextEdit

internal fun collectJavaWhitespaceEdits(source: String, formatted: String): MutableList<IndexedTextEdit> {
  val edits = mutableListOf<IndexedTextEdit>()
  var original = 0
  var changed = 0
  while (original < source.length || changed < formatted.length) {
    if (original < source.length && changed < formatted.length && source[original] == formatted[changed]) {
      original++
      changed++
      continue
    }

    val start = original
    val changedStart = changed
    while (original < source.length && source[original].isJavaLayoutWhitespace()) original++
    while (changed < formatted.length && formatted[changed].isJavaLayoutWhitespace()) changed++
    check(original != start || changed != changedStart) {
      "Java formatter changed non-whitespace text at source offset $start"
    }

    var end = original
    var changedEnd = changed
    while (end > start && changedEnd > changedStart && source[end - 1] == formatted[changedEnd - 1]) {
      end--
      changedEnd--
    }
    edits.add(IndexedTextEdit(start, end, formatted.substring(changedStart, changedEnd)))
  }
  return edits
}

private fun Char.isJavaLayoutWhitespace(): Boolean =
    this == ' ' || this == '\t' || this == '\n' || this == '\r' || this == '\u000c'
