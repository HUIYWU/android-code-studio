package org.jetbrains.kotlin.com.intellij.codeInsight.annoPackages

import org.jetbrains.kotlin.com.intellij.core.CoreApplicationEnvironment
import org.jetbrains.kotlin.com.intellij.mock.MockApplication

internal fun installJavaAnnotationPackages(application: MockApplication) {
  CoreApplicationEnvironment.registerExtensionPoint(
      application.extensionArea, AnnotationPackageSupport.EP_NAME, AnnotationPackageSupport::class.java,
  )
  val point = application.extensionArea.getExtensionPoint(AnnotationPackageSupport.EP_NAME)
  listOf(
      JetBrainsAnnotationSupport(), FindBugsAnnotationSupport(), AndroidAnnotationSupport(), JakartaAnnotationSupport(),
      Jsr305Support(), CheckerFrameworkSupport(), EclipseAnnotationSupport(), JSpecifyAnnotationSupport(),
  ).forEach { point.registerExtension(it, application) }
}
