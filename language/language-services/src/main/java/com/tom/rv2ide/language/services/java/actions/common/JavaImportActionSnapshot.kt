package com.tom.rv2ide.language.services.java.actions.common

import com.tom.rv2ide.editor.api.IEditor
import com.tom.rv2ide.progress.ICancelChecker
import com.tom.rv2ide.projects.FileManager
import com.tom.rv2ide.projects.models.ActiveDocumentSnapshot
import com.tom.rv2ide.projects.models.DocumentSnapshotIdentity
import io.github.rosemoe.sora.widget.CodeEditor

internal fun DocumentSnapshotIdentity.currentImportSnapshot(): ActiveDocumentSnapshot? =
    FileManager.getActiveDocumentSnapshot(file)?.takeIf { it.version == version && it.revision == revision }

internal fun DocumentSnapshotIdentity.isCurrentImportSnapshot(editor: CodeEditor): Boolean {
  if (editor.isReleased || (editor as? IEditor)?.file?.toPath()?.normalize() != file) return false
  val arguments = editor.extraArguments
  return arguments.getInt(IEditor.KEY_DOCUMENT_VERSION, -1) == version &&
      arguments.getLong(IEditor.KEY_DOCUMENT_REVISION, -1L) == revision && currentImportSnapshot() != null
}

internal fun DocumentSnapshotIdentity.cancelOnImportSnapshotChange(): ICancelChecker = object : ICancelChecker.Default() {
  override fun isCancelled(): Boolean {
    if (super.isCancelled()) return true
    val current = FileManager.getActiveDocument(file)
    val stale = current == null || synchronized(current) {
      current.version != version || current.revision != revision
    }
    if (stale) cancel()
    return stale
  }
}
