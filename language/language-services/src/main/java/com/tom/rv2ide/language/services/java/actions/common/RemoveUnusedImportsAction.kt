/*
 *  This file is part of AndroidCodeStudio.
 *
 *  AndroidCodeStudio is free software: you can redistribute it and/or modify
 *  it under the terms of the GNU General Public License as published by
 *  the Free Software Foundation, either version 3 of the License, or
 *  (at your option) any later version.
 *
 *  AndroidCodeStudio is distributed in the hope that it will be useful,
 *  but WITHOUT ANY WARRANTY; without even the implied warranty of
 *  MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 *  GNU General Public License for more details.
 *
 *  You should have received a copy of the GNU General Public License
 *   along with AndroidCodeStudio.  If not, see <https://www.gnu.org/licenses/>.
 */

package com.tom.rv2ide.language.services.java.actions.common

import com.tom.rv2ide.actions.ActionData
import com.tom.rv2ide.actions.markInvisible
import com.tom.rv2ide.actions.requireEditor
import com.tom.rv2ide.language.services.java.actions.BaseJavaCodeAction
import com.tom.rv2ide.language.services.java.interop.JavaPsiRemoveUnusedImportsParams
import com.tom.rv2ide.language.services.java.interop.JavaPsiServiceInterop
import com.tom.rv2ide.language.services.java.interop.JavaPsiTextEdit
import com.tom.rv2ide.projects.models.DocumentSnapshotIdentity
import com.tom.rv2ide.resources.R.string
import io.github.rosemoe.sora.widget.CodeEditor

class RemoveUnusedImportsAction : BaseJavaCodeAction() {

  override val id: String = "ide.editor.lsp.java.removeUnusedImports"
  override var label: String = ""
  override val titleTextRes: Int = string.action_remove_unused_imports

  override fun prepare(data: ActionData) {
    super.prepare(data)
    if (!visible) return
    val editor = data[CodeEditor::class.java]
    val identity = data[DocumentSnapshotIdentity::class.java]
    if (editor == null || identity == null || !identity.isCurrentImportSnapshot(editor)) {
      markInvisible()
      return
    }
    enabled = JavaPsiServiceInterop.isAvailable()
  }

  override suspend fun execAction(data: ActionData): Any {
    val identity = data[DocumentSnapshotIdentity::class.java] ?: return EmptyResult
    if (identity.currentImportSnapshot() == null) return EmptyResult
    val edits = JavaPsiServiceInterop.removeUnusedImports(
        JavaPsiRemoveUnusedImportsParams(
            identity.file, identity.version, identity.revision, identity.cancelOnImportSnapshotChange(),
        ),
    ) ?: return EmptyResult
    return PsiResult(identity, edits)
  }

  override fun postExec(data: ActionData, result: Any) {
    if (result !is PsiResult || result.edits.isEmpty()) return
    val editor = data.requireEditor()
    val identity = result.identity
    if (!identity.isCurrentImportSnapshot(editor) || result.edits.any {
          it.file.normalize() != identity.file || it.documentVersion != identity.version ||
              it.documentRevision != identity.revision
        }) return
    val text = editor.text
    text.beginBatchEdit()
    try {
      for (edit in result.edits) {
        text.delete(edit.startLine, edit.startColumn, edit.endLine, edit.endColumn)
      }
    } finally {
      text.endBatchEdit()
    }
  }

  private class PsiResult(val identity: DocumentSnapshotIdentity, val edits: List<JavaPsiTextEdit>)

  private object EmptyResult
}
