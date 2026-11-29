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
package com.tom.rv2ide.language.services.java.models;

import androidx.annotation.NonNull;
import com.tom.rv2ide.lsp.util.PrefBasedServerSettings;

/**
 * Server settings for the java language server.
 *
 * @author Akash Yadav
 */
public class JavaServerSettings extends PrefBasedServerSettings {

  private static JavaServerSettings instance;

  @NonNull
  public static JavaServerSettings getInstance() {
    if (instance == null) {
      instance = new JavaServerSettings();
    }

    return instance;
  }

  @Override
  public boolean diagnosticsEnabled() {
    return true;
  }
}
