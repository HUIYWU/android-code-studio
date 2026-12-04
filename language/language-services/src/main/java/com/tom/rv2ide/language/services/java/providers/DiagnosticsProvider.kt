/*
 *  This file is part of AndroidIDE.
 *
 *  AndroidIDE is free software: you can redistribute it and/or modify
 *  it under the terms of the GNU General Public License as published by
 *  the Free Software Foundation, either version 3 of the License, or
 *  (at your option) any later version.
 *
 *  AndroidIDE is distributed in the hope that it will be useful,
 *  but WITHOUT ANY WARRANTY; without even the implied warranty of
 *  MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 *  GNU General Public License for more details.
 *
 *  You should have received a copy of the GNU General Public License
 *   along with AndroidIDE.  If not, see <https://www.gnu.org/licenses/>.
 */
package com.tom.rv2ide.language.services.java.providers

import com.tom.rv2ide.language.compiler.javac.util.JavaDiagnosticUtils
import com.tom.rv2ide.language.services.java.compiler.CompileTask
import com.tom.rv2ide.language.services.java.diagnostics.JavaAbstractMethodsDiagnostic
import com.tom.rv2ide.language.services.java.models.DiagnosticCode
import com.tom.rv2ide.lsp.models.DiagnosticItem
import com.tom.rv2ide.lsp.models.DiagnosticSeverity
import com.tom.rv2ide.lsp.models.DiagnosticSeverity.WARNING
import com.tom.rv2ide.models.Range
import com.tom.rv2ide.progress.ProgressManager.Companion.abortIfCancelled
import com.tom.rv2ide.utils.DocumentUtils.isSameFile
import java.nio.file.Path
import java.nio.file.Paths
import java.util.Locale
import jdkx.tools.Diagnostic
import jdkx.tools.JavaFileObject
import openjdk.source.tree.CompilationUnitTree
import openjdk.source.tree.LineMap
import openjdk.tools.javac.tree.JCTree.JCClassDecl

/**
 * Finds errors and warnings from a compilation task.
 *
 * @author Akash Yadav
 */
object DiagnosticsProvider {

  /**
   * Finds diagnostics from the given task (only the diagnostics for the given file). The task
   * should be a valid task.
   *
   * As the file might be too long, the diagnostics list must be sorted so we can quickly binary
   * search the list when needed.
   *
   * @param task The compilation task to get diagnostics from.
   * @param file The file of which the diagnostics must be extracted.
   * @return The list of diagnostics retrieved from the task. Never null.
   */
  @JvmStatic
  fun findDiagnostics(
      task: CompileTask,
      file: Path?,
      documentVersion: Int = -1,
      documentRevision: Long = -1L,
  ): List<DiagnosticItem> {
    val sourcePath = file ?: return emptyList()
    val result = mutableListOf<DiagnosticItem>()
    var root: CompilationUnitTree? = null
    for (tree in task.roots) {
      abortIfCancelled()
      val path = Paths.get(tree.sourceFile.toUri())
      if (isSameFile(path, sourcePath)) {
        root = tree
        break
      }
    }

    abortIfCancelled()

    if (root == null) {
      // CompilationUnitTree for the file was not found
      // Can't do anything...
      return result
    }
    addCompilerErrors(task, root, result, sourcePath, documentVersion, documentRevision)
    abortIfCancelled()

    return result

  }

  private fun addCompilerErrors(
      task: CompileTask,
      root: CompilationUnitTree,
      result: MutableList<DiagnosticItem>,
      file: Path,
      documentVersion: Int,
      documentRevision: Long,
  ) {
    for (diagnostic in task.diagnostics) {
      if (diagnostic.source == null || diagnostic.source!!.toUri() != root.sourceFile.toUri()) {
        continue
      }
      if (diagnostic.startPosition == -1L || diagnostic.endPosition == -1L) {
        continue
      }
      result.add(asDiagnosticItem(diagnostic, root.lineMap, file, documentVersion, documentRevision))
    }
  }

  private fun asDiagnosticItem(
      diagnostic: Diagnostic<out JavaFileObject?>,
      lines: LineMap,
      file: Path,
      documentVersion: Int,
      documentRevision: Long,
  ): DiagnosticItem {
    abortIfCancelled()
    val result =
        DiagnosticItem(
            range = getDiagnosticRange(diagnostic, lines),
            severity = severityFor(diagnostic.kind),
            code = diagnostic.code,
            message = diagnostic.getMessage(Locale.getDefault()),
            source = "",
        )
    result.range.start.index = diagnostic.startPosition.toInt()
    result.range.end.index = diagnostic.endPosition.toInt()
    result.extra = diagnostic
    if (diagnostic.code == DiagnosticCode.DOES_NOT_OVERRIDE_ABSTRACT.id) {
      val tree = JavaDiagnosticUtils.asJCDiagnostic(diagnostic)?.tree as? JCClassDecl
      val baseType = tree?.extending ?: tree?.implementing?.head
      val baseTypeName = baseType?.type?.tsym?.getQualifiedName()?.toString() ?: baseType?.toString()
      result.extra = JavaAbstractMethodsDiagnostic(
          file.normalize(), documentVersion, documentRevision,
          diagnostic.startPosition.toInt(), tree?.name?.isEmpty() == true,
          tree?.name?.toString(), baseTypeName,
          diagnostic.startPosition.toInt(), diagnostic.endPosition.toInt(),
          JavaAbstractMethodsDiagnostic.Backend.JAVAC,
      )
    }
    return result
  }

  private fun getDiagnosticRange(
      diagnostic: Diagnostic<out JavaFileObject?>,
      lines: LineMap,
  ): Range {
    abortIfCancelled()
    val start = getPosition(diagnostic.startPosition, lines)
    val end = getPosition(diagnostic.endPosition, lines)
    return Range(start, end)
  }

  private fun getPosition(position: Long, lines: LineMap): com.tom.rv2ide.models.Position {
    abortIfCancelled()
    // decrement the numbers
    // to convert 1-based indexes to 0-based
    val line = (lines.getLineNumber(position) - 1).toInt()
    val column = (lines.getColumnNumber(position) - 1).toInt()
    return com.tom.rv2ide.models.Position(line, column)
  }

  private fun severityFor(kind: Diagnostic.Kind): DiagnosticSeverity {
    return when (kind) {
      Diagnostic.Kind.ERROR -> DiagnosticSeverity.ERROR
      Diagnostic.Kind.WARNING,
      Diagnostic.Kind.MANDATORY_WARNING -> WARNING
      Diagnostic.Kind.NOTE -> DiagnosticSeverity.INFO
      Diagnostic.Kind.OTHER -> DiagnosticSeverity.HINT
      else -> DiagnosticSeverity.HINT
    }
  }
}
