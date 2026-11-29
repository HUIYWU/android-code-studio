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

package com.tom.rv2ide.preferences

import androidx.preference.Preference
import com.tom.rv2ide.language.services.java.JavaCompilerProvider
import com.tom.rv2ide.language.services.java.compiler.SourceFileManager
import com.tom.rv2ide.language.services.java.kotlin.KotlinClassOutputProvider
import com.tom.rv2ide.preferences.internal.JavaPreferences
import com.tom.rv2ide.resources.R.drawable
import com.tom.rv2ide.resources.R.string
import kotlinx.parcelize.Parcelize

@Parcelize
internal class JavaCodeConfigurations(
    override val key: String = "idepref_editor_java",
    override val title: Int = string.idepref_editor_category_java,
    override val children: List<IPreference> = mutableListOf(),
) : IPreferenceGroup() {

  init {
    addPreference(GoogleImportOrder())
    addPreference(JavaModernDiagnosticsEnabled())

  }
}

/** @author Akash Yadav */
@Parcelize
private class GoogleImportOrder(
    override val key: String = JavaPreferences.GOOGLE_IMPORT_ORDER,
    override val title: Int = string.idepref_java_googleImportOrder_title,
    override val summary: Int? = string.idepref_java_googleImportOrder_summary,
    override val icon: Int? = drawable.ic_format_code,
) :
    SwitchPreference(
        getValue = JavaPreferences::googleImportOrder::get,
        setValue = JavaPreferences::googleImportOrder::set,
    )

@Parcelize
private class JavaModernDiagnosticsEnabled(
    override val key: String = JavaPreferences.JAVA_MODERN_DIAGNOSTICS_ENABLED,
    override val title: Int = string.idepref_java_modernDiagnosticsEnabled_title,
    override val summary: Int? = string.idepref_java_modernDiagnosticsEnabled_summary,
    override val icon: Int? = drawable.ic_compilation_error,
) :
    SwitchPreference(
        getValue = JavaPreferences::isModernDiagnosticsEnabled::get,
        setValue = JavaPreferences::isModernDiagnosticsEnabled::set,
    ) {
  override fun onPreferenceChanged(preference: Preference, newValue: Any?): Boolean {
    val enabled = newValue as? Boolean ?: JavaPreferences.isModernDiagnosticsEnabled
    JavaPreferences.isModernDiagnosticsEnabled = enabled

    // CLASS_PATH is fixed when SourceFileManager is created. Recreate Java analysis state so the
    // next request observes the selected diagnostics backend.
    JavaCompilerProvider.getInstance().destroy()
    SourceFileManager.clearCache()
    KotlinClassOutputProvider.clearCache()
    return true
  }
}
