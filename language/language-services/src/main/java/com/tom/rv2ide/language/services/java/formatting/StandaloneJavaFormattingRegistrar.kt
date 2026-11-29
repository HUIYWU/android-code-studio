package com.tom.rv2ide.language.services.java.formatting

import org.jetbrains.kotlin.analysis.api.KaImplementationDetail
import org.jetbrains.kotlin.analysis.api.standalone.base.projectStructure.AnalysisApiSimpleServiceRegistrar
import org.jetbrains.kotlin.com.intellij.core.CoreApplicationEnvironment
import org.jetbrains.kotlin.com.intellij.formatting.Formatter
import org.jetbrains.kotlin.com.intellij.formatting.FormatterImpl
import org.jetbrains.kotlin.com.intellij.lang.LanguageExtensionPoint
import org.jetbrains.kotlin.com.intellij.lang.java.JavaLanguage
import org.jetbrains.kotlin.com.intellij.mock.MockApplication
import org.jetbrains.kotlin.com.intellij.openapi.Disposable
import org.jetbrains.kotlin.com.intellij.openapi.editor.impl.DocumentWriteAccessGuard
import org.jetbrains.kotlin.com.intellij.psi.codeStyle.CodeStyleSettings
import org.jetbrains.kotlin.com.intellij.psi.codeStyle.CodeStyleSettingsService
import org.jetbrains.kotlin.com.intellij.psi.codeStyle.CodeStyleSettingsServiceListener
import org.jetbrains.kotlin.com.intellij.psi.codeStyle.CommonCodeStyleSettings
import org.jetbrains.kotlin.com.intellij.psi.codeStyle.CustomCodeStyleSettingsFactory
import org.jetbrains.kotlin.com.intellij.psi.codeStyle.DocCommentSettings
import org.jetbrains.kotlin.com.intellij.psi.codeStyle.FileIndentOptionsProvider
import org.jetbrains.kotlin.com.intellij.psi.codeStyle.FileTypeIndentOptionsFactory
import org.jetbrains.kotlin.com.intellij.psi.codeStyle.JavaCodeStyleSettings
import org.jetbrains.kotlin.com.intellij.psi.codeStyle.LanguageCodeStyleProvider
import org.jetbrains.kotlin.com.intellij.psi.formatter.JavaWhiteSpaceFormattingStrategy
import org.jetbrains.kotlin.com.intellij.psi.formatter.LanguageWhiteSpaceFormattingStrategy
import org.jetbrains.kotlin.com.intellij.psi.formatter.java.LegacyChainedMethodCallsBlockBuilder

@OptIn(KaImplementationDetail::class)
internal object StandaloneJavaFormattingRegistrar : AnalysisApiSimpleServiceRegistrar() {
  override fun registerApplicationServices(application: MockApplication) {
    val area = application.extensionArea
    CoreApplicationEnvironment.registerExtensionPoint(
        area, DocumentWriteAccessGuard.EP_NAME, DocumentWriteAccessGuard::class.java,
    )
    CoreApplicationEnvironment.registerExtensionPoint(
        area, FileIndentOptionsProvider.EP_NAME, FileIndentOptionsProvider::class.java,
    )
    CoreApplicationEnvironment.registerExtensionPoint(
        area, LanguageWhiteSpaceFormattingStrategy.EP_NAME, LanguageExtensionPoint::class.java,
    )
    val strategy = LanguageWhiteSpaceFormattingStrategy.INSTANCE
    if (strategy.forLanguage(JavaLanguage.INSTANCE) == null) {
      strategy.addExplicitExtension(JavaLanguage.INSTANCE, JavaWhiteSpaceFormattingStrategy())
    }

    val chainedCallsKey = LegacyChainedMethodCallsBlockBuilder.COMPATIBILITY_KEY
    if (System.getProperty(chainedCallsKey) == null) System.setProperty(chainedCallsKey, "false")

    if (application.getService(Formatter::class.java) == null) {
      application.registerService(Formatter::class.java, FormatterImpl())
    }
    if (application.getService(CodeStyleSettingsService::class.java) == null) {
      application.registerService(CodeStyleSettingsService::class.java, StandaloneJavaCodeStyleSettingsService())
    }
  }
}

private class StandaloneJavaCodeStyleSettingsService : CodeStyleSettingsService {
  private val providers: List<LanguageCodeStyleProvider> = listOf(StandaloneJavaCodeStyleProvider)

  override fun getLanguageCodeStyleProviders(): List<LanguageCodeStyleProvider> = providers

  override fun getCustomCodeStyleSettingsFactories(): List<CustomCodeStyleSettingsFactory> = providers

  override fun getFileTypeIndentOptionsFactories(): List<FileTypeIndentOptionsFactory> = emptyList()

  override fun addListener(listener: CodeStyleSettingsServiceListener, disposable: Disposable?) = Unit
}

private object StandaloneJavaCodeStyleProvider : LanguageCodeStyleProvider {
  override fun getLanguage(): JavaLanguage = JavaLanguage.INSTANCE

  override fun getDefaultCommonSettings(): CommonCodeStyleSettings =
      CommonCodeStyleSettings(JavaLanguage.INSTANCE).apply { initIndentOptions() }

  override fun createCustomSettings(settings: CodeStyleSettings): JavaCodeStyleSettings =
      JavaCodeStyleSettings(settings)

  override fun getDocCommentSettings(rootSettings: CodeStyleSettings): DocCommentSettings =
      DocCommentSettings.DEFAULTS

  override fun getSupportedFields(): Set<String> = emptySet()

  override fun usesCommonKeepLineBreaks(): Boolean = true
}
