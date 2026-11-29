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

package com.tom.rv2ide.preferences.internal

/** @author Akash Yadav */
@Suppress("MemberVisibilityCanBePrivate")
object JavaPreferences {

  const val GOOGLE_IMPORT_ORDER = "idepref_editor_java_googleCodeStyle"
  const val JAVA_MODERN_DIAGNOSTICS_ENABLED = "idepref_editor_java_modernDiagnosticsEnabled"

  var googleImportOrder: Boolean
    get() = prefManager.getBoolean(GOOGLE_IMPORT_ORDER, false)
    set(value) {
      prefManager.putBoolean(GOOGLE_IMPORT_ORDER, value)
    }

  /** Whether Java diagnostics come from the IntelliJ Java codeserver instead of javac. */
  var isModernDiagnosticsEnabled: Boolean
    get() = prefManager.getBoolean(JAVA_MODERN_DIAGNOSTICS_ENABLED, true)
    set(value) {
      prefManager.putBoolean(JAVA_MODERN_DIAGNOSTICS_ENABLED, value)
    }


}
