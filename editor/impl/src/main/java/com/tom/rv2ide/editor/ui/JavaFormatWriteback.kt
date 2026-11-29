package com.tom.rv2ide.editor.ui

import com.tom.rv2ide.lsp.models.CodeFormatResult
import com.tom.rv2ide.lsp.models.IndexedTextEdit
import io.github.rosemoe.sora.text.Content
import java.io.File

internal class JavaFormatStamp(
    val file: File,
    val content: Content,
    private val version: Int,
    private val revision: Long,
) {
  private val contentVersion = content.documentVersion

  fun matches(file: File?, content: Content, version: Int, revision: Long): Boolean =
      this.file == file && this.content === content && this.version == version &&
          this.revision == revision && contentVersion == content.documentVersion
}

internal fun collectJavaFormatEdits(source: String, result: CodeFormatResult): List<IndexedTextEdit> {
  require(result.edits.isEmpty()) { "Java formatting requires source offsets" }
  if (result.indexedTextEdits.isEmpty()) return emptyList()
  require(result.isIndexed) { "Java formatting requires indexed edits" }

  var previousStart: Int? = null
  return result.indexedTextEdits.sortedByDescending { it.start }.filter { edit ->
    require(edit.start in 0..edit.end && edit.end <= source.length) { "Invalid Java format edit range" }
    val upper = previousStart
    require(upper == null || (edit.start < upper && edit.end <= upper)) { "Overlapping Java format edits" }
    require(!source.splitsCrLf(edit.start) && !source.splitsCrLf(edit.end)) { "Java format edit splits CRLF" }
    previousStart = edit.start
    val replacement = edit.newText.toString()
    edit.end - edit.start != replacement.length ||
        !source.regionMatches(edit.start, replacement, 0, replacement.length)
  }
}

private const val MAX_FORMAT_EDIT_GAP = 64
private const val MAX_FORMAT_MERGE_LENGTH = 512

internal class JavaFormatEditPlan(
    val edits: List<IndexedTextEdit>,
    val merges: List<JavaFormatMerge>,
)

internal class JavaFormatMerge(
    val first: Int,
    val afterLast: Int,
    val replacement: IndexedTextEdit,
)

internal fun planJavaFormatEdits(source: String, result: CodeFormatResult): JavaFormatEditPlan {
  val edits = collectJavaFormatEdits(source, result)
  val merges = ArrayList<JavaFormatMerge>()
  var first = 0
  while (first < edits.size) {
    val right = edits[first]
    val end = right.end
    var start = right.start
    var replacementLength = right.newText.length
    var replayEvents = replayEventCount(end - start, replacementLength)
    var afterLast = first + 1
    while (afterLast < edits.size) {
      val next = edits[afterLast]
      val gap = start - next.end
      val nextLength = next.newText.length
      if (gap > MAX_FORMAT_EDIT_GAP || end - next.start > MAX_FORMAT_MERGE_LENGTH ||
          nextLength > MAX_FORMAT_MERGE_LENGTH - replacementLength - gap ||
          next.start == 0 && end == source.length) break
      start = next.start
      replacementLength += gap + nextLength
      replayEvents += replayEventCount(next.end - next.start, nextLength)
      afterLast++
    }
    if (replayEvents > replayEventCount(end - start, replacementLength)) {
      val replacement = buildString(replacementLength) {
        var sourceStart = start
        for (index in afterLast - 1 downTo first) {
          val edit = edits[index]
          append(source, sourceStart, edit.start)
          append(edit.newText)
          sourceStart = edit.end
        }
      }
      merges += JavaFormatMerge(first, afterLast, IndexedTextEdit(start, end, replacement))
    }
    first = afterLast
  }
  return JavaFormatEditPlan(edits, merges)
}

internal fun applyJavaFormatEdits(content: Content, plan: JavaFormatEditPlan): Int {
  val cursor = if (plan.merges.isNotEmpty() && content.isCursorCreated) content.cursor else null
  val left = cursor?.left ?: -1
  val right = cursor?.right ?: -1
  var index = 0
  var mergeIndex = 0
  var replacements = 0
  content.beginBatchEdit()
  try {
    while (index < plan.edits.size) {
      val merge = plan.merges.getOrNull(mergeIndex)
      val edit = if (merge != null && merge.first == index) {
        mergeIndex++
        val grouped = merge.replacement
        if (left in grouped.start..grouped.end || right in grouped.start..grouped.end) {
          plan.edits[index++]
        } else {
          index = merge.afterLast
          grouped
        }
      } else {
        plan.edits[index++]
      }
      content.replace(edit.start, edit.end, edit.newText)
      replacements++
    }
  } finally {
    content.endBatchEdit()
  }
  return replacements
}

private fun replayEventCount(removed: Int, inserted: Int): Int =
    (if (removed != 0) 1 else 0) + (if (inserted != 0) 1 else 0)

private fun String.splitsCrLf(offset: Int): Boolean =
    offset > 0 && offset < length && this[offset - 1] == '\r' && this[offset] == '\n'
