package com.tom.rv2ide.language.services.kotlin.backend.analysis.services

import android.content.ComponentCallbacks
import android.content.res.Configuration
import android.content.res.Resources
import com.tom.rv2ide.app.BaseApplication
import com.tom.rv2ide.eventbus.events.preferences.PreferenceChangeEvent
import com.tom.rv2ide.language.services.kotlin.backend.analysis.scheduler.AnalysisApiGuard
import com.tom.rv2ide.language.services.kotlin.backend.analysis.source.LiveJavaFileManager
import com.tom.rv2ide.language.services.kotlin.logging.KlsLogs
import com.tom.rv2ide.preferences.internal.GeneralPreferences
import com.tom.rv2ide.progress.ICancelChecker
import com.tom.rv2ide.resources.localization.LocaleProvider
import java.util.Locale
import org.greenrobot.eventbus.EventBus
import org.greenrobot.eventbus.Subscribe
import org.greenrobot.eventbus.ThreadMode
import org.jetbrains.kotlin.com.intellij.DynamicBundle
import org.jetbrains.kotlin.com.intellij.core.CoreApplicationEnvironment
import org.jetbrains.kotlin.com.intellij.diagnostic.LoadingState
import org.jetbrains.kotlin.com.intellij.l10n.LocalizationStateService
import org.jetbrains.kotlin.com.intellij.mock.MockApplication
import org.jetbrains.kotlin.com.intellij.openapi.Disposable
import org.jetbrains.kotlin.com.intellij.openapi.application.ApplicationManager
import org.jetbrains.kotlin.com.intellij.openapi.extensions.DefaultPluginDescriptor
import org.jetbrains.kotlin.com.intellij.openapi.extensions.PluginId
import org.jetbrains.kotlin.com.intellij.util.concurrency.ThreadingAssertions

internal class LiveDiagnosticLocalization private constructor() : LocalizationStateService, ComponentCallbacks, Disposable {
  companion object {
    fun install(application: MockApplication): LiveDiagnosticLocalization {
      application.getService(LocalizationStateService::class.java)?.let {
        return it as LiveDiagnosticLocalization
      }
      CoreApplicationEnvironment.registerExtensionPoint(
          application.extensionArea, DynamicBundle.LanguageBundleEP.EP_NAME, DynamicBundle.LanguageBundleEP::class.java,
      )
      val descriptor = DefaultPluginDescriptor(
          PluginId.getId("com.tom.rv2ide.java.localization"), LiveDiagnosticLocalization::class.java.classLoader,
      )
      val bundle = DynamicBundle.LanguageBundleEP().apply {
        locale = "zh-CN"
        displayName = "简体中文"
        setPluginDescriptor(descriptor)
      }
      application.extensionArea.getExtensionPoint(DynamicBundle.LanguageBundleEP.EP_NAME)
          .registerExtension(bundle, descriptor, application)
      val service = LiveDiagnosticLocalization()
      application.registerService(LocalizationStateService::class.java, service)
      if (!LoadingState.CONFIGURATION_STORE_INITIALIZED.isOccurred) {
        LoadingState.setCurrentState(LoadingState.CONFIGURATION_STORE_INITIALIZED)
      }
      DynamicBundle.clearCache()
      EventBus.getDefault().register(service)
      BaseApplication.getBaseInstance().registerComponentCallbacks(service)
      return service
    }

    private fun supportedLocale(locale: Locale): String =
        if (locale.language == "zh" && locale.script != "Hant" &&
            (locale.country.isEmpty() || locale.country == "CN" || locale.country == "SG")) "zh-CN" else "en"

    private fun preferredLocale(): String {
      val selected = GeneralPreferences.selectedLocale
      val locale = selected?.let(LocaleProvider::getLocale) ?: Resources.getSystem().configuration.locales[0]
      return supportedLocale(locale)
    }
  }

  @Volatile private var selected = preferredLocale()
  private val javaFiles = LinkedHashSet<LiveJavaFileManager>()

  fun attach(files: LiveJavaFileManager) = AnalysisApiGuard.withAccess(ICancelChecker.NOOP) {
    javaFiles.add(files)
    Unit
  }

  fun detach(files: LiveJavaFileManager) = AnalysisApiGuard.withAccess(ICancelChecker.NOOP) {
    javaFiles.remove(files)
    Unit
  }

  override fun getSelectedLocale(): String = selected

  override fun getLastSelectedLocale(): String = selected

  override fun isRestartRequired(): Boolean = false

  override fun resetLocaleIfNeeded() = Unit

  override fun setSelectedLocale(locale: String) {
    ThreadingAssertions.assertEventDispatchThread()
    val next = supportedLocale(Locale.forLanguageTag(locale))
    AnalysisApiGuard.withAccess(ICancelChecker.NOOP) {
      if (selected == next) return@withAccess
      ApplicationManager.getApplication().runWriteAction {
        selected = next
        DynamicBundle.clearCache()
        javaFiles.forEach { it.localeChanged() }
      }
    }
  }

  override fun setSelectedLocale(locale: String, ignoreRestart: Boolean?) = setSelectedLocale(locale)

  private fun updateFromPreferences() {
    onJavaDocumentEdt { setSelectedLocale(preferredLocale()) }.whenComplete { _, error ->
      if (error != null) KlsLogs.error("Diagnostic locale change failed", error)
    }
  }

  @Subscribe(threadMode = ThreadMode.POSTING)
  fun onPreferenceChanged(event: PreferenceChangeEvent) {
    if (event.key == GeneralPreferences.SELECTED_LOCALE) updateFromPreferences()
  }

  override fun onConfigurationChanged(newConfig: Configuration) {
    if (GeneralPreferences.selectedLocale == null) updateFromPreferences()
  }

  override fun onLowMemory() = Unit

  override fun dispose() {
    EventBus.getDefault().unregister(this)
    BaseApplication.getBaseInstance().unregisterComponentCallbacks(this)
    AnalysisApiGuard.withAccess(ICancelChecker.NOOP) { javaFiles.clear() }
  }
}
