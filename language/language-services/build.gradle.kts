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

import com.tom.rv2ide.build.config.BuildConfig
import org.gradle.api.tasks.testing.Test


plugins {
  id("com.android.library")
  id("kotlin-android")
  id("kotlin-kapt")
}
val ktAnalysisEngineJar =
    rootProject.file("docs/misc/kotlin-android/analysis-api-standalone-embeddable-for-ide-2.3.255-SNAPSHOT.jar")

android {
  namespace = "${BuildConfig.packageName}.language.services"

  sourceSets {
    getByName("androidTest") {
      assets.srcDirs(rootProject.file("utilities/framework-stubs/libs"))
    }
  }
}

configurations.named("androidTestImplementation") {
  exclude(group = "org.jetbrains.kotlin", module = "kotlin-android-extensions-runtime")
}

tasks.withType<Test>().configureEach {
  // Workspace integration tests launch this standalone Tooling API artifact in a child process.

  dependsOn(":tooling:impl:jar")
  
  val home = System.getenv("HOME")
  val hostNativeLibraryDir =
      rootProject.file("$home/usr/jvm-test-lib").absoluteFile
  systemProperty("java.library.path", hostNativeLibraryDir.absolutePath)
  jvmArgs("--add-opens=java.base/java.util=ALL-UNNAMED")
}

kapt {
  arguments {
    arg("eventBusIndex", "${BuildConfig.packageName}.events.LanguageServicesEventsIndex")
  }
}
dependencies {
  testImplementation(libs.tests.junit)
  testImplementation(libs.tests.robolectric)
  testImplementation(projects.testing.lspTest)

  androidTestImplementation(libs.tests.junit)
  androidTestImplementation(libs.tests.androidx.junit)
  androidTestImplementation(libs.tests.androidx.test.runner)

  kapt(projects.annotation.processors)
  kapt(libs.google.auto.service)

  api(projects.core.indexingApi)
  api(projects.core.projectdata)

  implementation(libs.androidide.ts)
  implementation(libs.androidide.ts.java)
  implementation(libs.androidide.ts.kotlin)
  implementation(libs.androidx.annotation)
  implementation(libs.androidx.appcompat)
  implementation(libs.common.editor)
  implementation(libs.common.javaparser)
  implementation(libs.common.utilcode)

  implementation(libs.google.auto.service.annotations)
  implementation(libs.google.guava)
  implementation(libs.google.gson)
  implementation(libs.google.material)

  implementation(projects.core.actions)
  implementation(projects.core.common)
  implementation(projects.core.lspApi)
  implementation(projects.core.projects)
  implementation(projects.core.resources)
  implementation(projects.editor.api)
  implementation(projects.utilities.shared)
  implementation(projects.language.compilerServices)

  implementation(libs.composite.javac)
  implementation(libs.composite.javapoet)
  implementation(libs.composite.jaxp)
  implementation(libs.composite.jdkJdeps)
  implementation(libs.composite.jdt)

  implementation(libs.androidx.core.ktx)
  implementation(libs.common.kotlin)

  implementation(files(ktAnalysisEngineJar))
  implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.6.3")
  implementation(libs.kotlin.metadata.jvm)
  implementation(libs.asm)
  
  // LSP4J dependencies for external process kotlin-language-server
  implementation(libs.org.eclipse.lsp4j.lsp4j)
  implementation(libs.org.eclipse.lsp4j.jsonrpc)

}
