package org.jetbrains.kotlin.com.intellij.openapi.roots

import org.jetbrains.kotlin.com.intellij.core.CoreApplicationEnvironment
import org.jetbrains.kotlin.com.intellij.mock.MockApplication

internal fun installProjectRootTestSourcesFilter(application: MockApplication) {
  val name = "org.jetbrains.kotlin.com.intellij.testSourcesFilter"
  val area = application.extensionArea
  if (!area.hasExtensionPoint(name)) {
    CoreApplicationEnvironment.registerExtensionPoint(area, name, TestSourcesFilter::class.java)
  }
  val point = area.getExtensionPoint<TestSourcesFilter>(name)
  if (point.extensionList.none { it is ProjectRootTestSourcesFilter }) {
    point.registerExtension(ProjectRootTestSourcesFilter(), application)
  }
}
