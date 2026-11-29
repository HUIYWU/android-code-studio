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
import com.tom.rv2ide.language.services.java.JavaLanguageServer
import com.tom.rv2ide.language.services.java.actions.BaseJavaCodeAction
import com.tom.rv2ide.lsp.models.IndexedTextEdit
import com.tom.rv2ide.preferences.internal.JavaPreferences
import com.tom.rv2ide.projects.models.DocumentSnapshotIdentity
import com.tom.rv2ide.resources.R.string
import io.github.rosemoe.sora.widget.CodeEditor

class OrganizeImportsAction : BaseJavaCodeAction() {

  override val id: String = "lsp_java_organizeImports"
  override var label: String = ""
  override val titleTextRes: Int = string.action_organize_imports

  override fun prepare(data: ActionData) {
    super.prepare(data)
    if (!visible) return
    val editor = data[CodeEditor::class.java]
    val identity = data[DocumentSnapshotIdentity::class.java]
    if (editor == null || identity == null || !identity.isCurrentImportSnapshot(editor)) markInvisible()
  }

  override suspend fun execAction(data: ActionData): Any {
    val identity = data[DocumentSnapshotIdentity::class.java] ?: return false
    val snapshot = identity.currentImportSnapshot() ?: return false
    val server = requireNotNull(data[JavaLanguageServer::class.java])
    val edit = server.organizeImports(
        snapshot.content, JavaPreferences.googleImportOrder, identity.cancelOnImportSnapshotChange(),
    ) ?: return false
    return Result(identity, edit)
  }

  override fun postExec(data: ActionData, result: Any) {
    if (result !is Result) return
    val editor = data.requireEditor()
    if (!result.identity.isCurrentImportSnapshot(editor)) return
    editor.text.replace(result.edit.start, result.edit.end, result.edit.newText)
  }

  private class Result(val identity: DocumentSnapshotIdentity, val edit: IndexedTextEdit)
}
