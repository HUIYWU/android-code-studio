package com.tom.rv2ide.actions.etc

import android.content.Context
import android.view.MenuItem
import androidx.core.content.ContextCompat
import com.tom.rv2ide.R as AppR
import com.tom.rv2ide.actions.ActionData
import com.tom.rv2ide.actions.EditorActivityAction
import com.tom.rv2ide.resources.R

internal class ToggleEditorModeAction(context: Context, override val order: Int) :
    EditorActivityAction() {

  companion object {
    const val ID = "ide.editor.mode.toggle"
  }

  override val id = ID
  override var requiresUIThread = true

  private val editIcon = ContextCompat.getDrawable(context, AppR.drawable.ic_edit)
  private val browseIcon = ContextCompat.getDrawable(context, R.drawable.ic_visibility)
  private val switchToEdit = context.getString(R.string.editor_switch_to_edit_mode)
  private val switchToBrowse = context.getString(R.string.editor_switch_to_browse_mode)

  override fun prepare(data: ActionData) {
    super.prepare(data)
    val browseMode = data.getActivity()?.isBrowseMode == true
    icon = if (browseMode) browseIcon else editIcon
    label = if (browseMode) switchToEdit else switchToBrowse
  }

  override fun getShowAsActionFlags(data: ActionData) = MenuItem.SHOW_AS_ACTION_ALWAYS

  override suspend fun execAction(data: ActionData): Boolean {
    val activity = data.getActivity() ?: return false
    activity.toggleEditorMode()
    return true
  }
}
