package com.tom.rv2ide.language.services.kotlin.backend.analysis.environment

import org.jetbrains.kotlin.K1Deprecation
import org.jetbrains.kotlin.analysis.api.standalone.base.projectStructure.StandaloneProjectFactory
import org.jetbrains.kotlin.cli.jvm.compiler.KotlinCoreApplicationEnvironment
import org.jetbrains.kotlin.cli.jvm.compiler.KotlinCoreApplicationEnvironmentMode
import org.jetbrains.kotlin.cli.jvm.compiler.KotlinCoreEnvironment.Companion.getOrCreateApplicationEnvironmentForProduction
import org.jetbrains.kotlin.cli.jvm.compiler.KotlinCoreEnvironment.Companion.underApplicationLock
import org.jetbrains.kotlin.cli.jvm.compiler.KotlinCoreProjectEnvironment
import com.tom.rv2ide.language.services.kotlin.backend.analysis.services.LiveJavaDocumentCommitServices
import com.tom.rv2ide.language.services.kotlin.backend.analysis.services.LiveDiagnosticLocalization
import org.jetbrains.kotlin.com.intellij.openapi.Disposable
import org.jetbrains.kotlin.com.intellij.openapi.util.Disposer
import org.jetbrains.kotlin.config.CompilerConfiguration

@OptIn(K1Deprecation::class)
internal object KotlinProjectEnvironmentBootstrap {
  private var applicationEnvironment: KotlinCoreApplicationEnvironment? = null
  private val pin = Disposer.newDisposable("acs-kotlin-application-environment-pin")

  fun createProjectEnvironment(
      projectDisposable: Disposable,
      configuration: CompilerConfiguration,
  ): KotlinCoreProjectEnvironment {
    val pinnedEnvironment = underApplicationLock {
      val environment = applicationEnvironment
          ?: getOrCreateApplicationEnvironmentForProduction(pin, configuration).also {
            applicationEnvironment = it
          }
      LiveJavaDocumentCommitServices.install(environment.application)
      LiveDiagnosticLocalization.install(environment.application)
      environment
    }
    val projectEnvironment = StandaloneProjectFactory.createProjectEnvironment(
        projectDisposable,
        KotlinCoreApplicationEnvironmentMode.Production,
        configuration,
    )
    check(projectEnvironment.environment === pinnedEnvironment) {
      "Standalone project uses a different application environment"
    }
    return projectEnvironment
  }
}
