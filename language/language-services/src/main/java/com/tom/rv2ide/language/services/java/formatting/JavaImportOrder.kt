package com.tom.rv2ide.language.services.java.formatting

import com.tom.rv2ide.lsp.models.IndexedTextEdit
import com.tom.rv2ide.progress.ICancelChecker
import org.jetbrains.kotlin.com.intellij.openapi.util.text.StringUtil
import org.jetbrains.kotlin.com.intellij.psi.JavaTokenType
import org.jetbrains.kotlin.com.intellij.psi.PsiComment
import org.jetbrains.kotlin.com.intellij.psi.PsiImportStatement
import org.jetbrains.kotlin.com.intellij.psi.PsiImportStaticStatement
import org.jetbrains.kotlin.com.intellij.psi.PsiJavaFile
import org.jetbrains.kotlin.com.intellij.psi.impl.source.tree.JavaSourceUtil
import org.jetbrains.kotlin.com.intellij.psi.util.PsiTreeUtil

internal fun collectJavaImportOrderEdit(
    file: PsiJavaFile,
    source: String,
    googleOrder: Boolean,
    cancelChecker: ICancelChecker,
): IndexedTextEdit? {
  val list = file.importList ?: return null
  val statements = list.allImportStatements
  if (statements.size < 2 || PsiTreeUtil.hasErrorElements(list)) return null

  val separator = StringUtil.detectSeparators(source)?.separatorString ?: "\n"
  val run = ArrayList<ImportEntry>()
  val changes = ArrayList<IndexedTextEdit>()
  fun finishRun() {
    if (run.size > 1) {
      val start = run.first().start
      val end = run.last().end
      val sorted = run.sortedWith(importOrder)
      val replacement = buildString(end - start) {
        var previous: ImportEntry? = null
        for (entry in sorted) {
          if (previous != null) {
            append(separator)
            if (previous.isStatic != entry.isStatic || !googleOrder &&
                (previous.group != entry.group || previous.topLevel != entry.topLevel)) {
              append(separator)
            }
          }
          append(source, entry.start, entry.end)
          previous = entry
        }
        val next = source.getOrNull(skipImportSpaces(source, end))
        if (next != null && next != '\n' && next != '\r' &&
            commentAt(file, sorted.last().end - 1)?.tokenType == JavaTokenType.END_OF_LINE_COMMENT) {
          append(separator)
        }
      }
      if (replacement.length != end - start || !source.regionMatches(start, replacement, 0, replacement.length)) {
        changes += IndexedTextEdit(start, end, replacement)
      }
    }
    run.clear()
  }

  for (statement in statements) {
    cancelChecker.abortIfCancelled()
    if (statement !is PsiImportStatement && statement !is PsiImportStaticStatement) {
      finishRun()
      continue
    }
    val reference = statement.importReference
    if (reference == null) {
      finishRun()
      continue
    }
    val range = statement.textRange
    if (run.isNotEmpty() && !isImportGap(source, run.last().end, range.startOffset)) finishRun()
    val name = JavaSourceUtil.getReferenceText(reference) + if (statement.isOnDemand) ".*" else ""
    val topLevel = name.substringBefore('.')
    run += ImportEntry(
        range.startOffset, trailingCommentEnd(file, source, range.endOffset),
        statement is PsiImportStaticStatement, name, topLevel,
        if (googleOrder) 0 else aospGroup(name, topLevel),
    )
  }
  finishRun()
  cancelChecker.abortIfCancelled()
  if (changes.size <= 1) return changes.firstOrNull()

  val start = changes.first().start
  val end = changes.last().end
  val combined = buildString(end - start) {
    var offset = start
    for (edit in changes) {
      append(source, offset, edit.start)
      append(edit.newText)
      offset = edit.end
    }
  }
  return IndexedTextEdit(start, end, combined)
}

private fun aospGroup(name: String, topLevel: String): Int = when {
  topLevel == "android" || topLevel == "androidx" || topLevel == "dalvik" ||
      topLevel == "libcore" || name.startsWith("com.android.") -> 0
  topLevel == "java" || topLevel == "javax" -> 2
  else -> 1
}

private fun isImportGap(source: String, start: Int, end: Int): Boolean {
  for (offset in start until end) {
    val char = source[offset]
    if (!char.isImportSpace() && char != '\n' && char != '\r') return false
  }
  return true
}

private fun skipImportSpaces(source: String, start: Int): Int {
  var offset = start
  while (offset < source.length && source[offset].isImportSpace()) offset++
  return offset
}

private fun commentAt(file: PsiJavaFile, offset: Int): PsiComment? {
  val leaf = file.findElementAt(offset) ?: return null
  return PsiTreeUtil.getParentOfType(leaf, PsiComment::class.java, false)
}

private fun trailingCommentEnd(file: PsiJavaFile, source: String, statementEnd: Int): Int {
  var end = statementEnd
  while (true) {
    val offset = skipImportSpaces(source, end)
    if (source.getOrNull(offset) != '/') return end
    val range = commentAt(file, offset)?.textRange ?: return end
    if (range.startOffset != offset) return end
    end = range.endOffset
  }
}

private fun Char.isImportSpace(): Boolean = this == ' ' || this == '\t' || this == '\u000c'

private data class ImportEntry(
    val start: Int,
    val end: Int,
    val isStatic: Boolean,
    val name: String,
    val topLevel: String,
    val group: Int,
)

private val importOrder = compareByDescending<ImportEntry> { it.isStatic }.thenBy { it.group }.thenBy { it.name }
