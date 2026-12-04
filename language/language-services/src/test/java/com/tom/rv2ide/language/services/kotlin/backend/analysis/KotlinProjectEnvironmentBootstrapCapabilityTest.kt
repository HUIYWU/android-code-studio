package com.tom.rv2ide.language.services.kotlin.backend.analysis

import com.tom.rv2ide.app.BaseApplication
import com.tom.rv2ide.language.services.java.formatting.StandaloneJavaFormatter
import com.tom.rv2ide.language.services.kotlin.backend.analysis.environment.KotlinProjectEnvironmentBootstrap
import com.tom.rv2ide.language.services.kotlin.backend.analysis.environment.LiveAnalysisEnvironment
import com.tom.rv2ide.language.services.kotlin.backend.analysis.services.LiveJavaDocumentCommitProcessor
import com.tom.rv2ide.language.services.kotlin.backend.analysis.services.LiveJavaDocumentCommitServices
import com.tom.rv2ide.language.services.kotlin.backend.analysis.services.LiveJavaFileDocumentManager
import com.tom.rv2ide.language.services.kotlin.classpath.KotlinProjectClasspathProvider
import org.jetbrains.kotlin.K1Deprecation
import org.jetbrains.kotlin.cli.common.CLIConfigurationKeys
import org.jetbrains.kotlin.cli.jvm.compiler.KotlinCoreEnvironment.Companion.underApplicationLock
import org.jetbrains.kotlin.com.intellij.openapi.application.ApplicationManager
import org.jetbrains.kotlin.com.intellij.openapi.fileEditor.FileDocumentManager
import org.jetbrains.kotlin.com.intellij.openapi.util.Disposer
import org.jetbrains.kotlin.com.intellij.psi.impl.DocumentCommitProcessor
import org.jetbrains.kotlin.com.intellij.psi.PsiManager
import org.jetbrains.kotlin.config.CompilerConfiguration
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(K1Deprecation::class)
@RunWith(RobolectricTestRunner::class)
@Config(application = BaseApplication::class)
class KotlinProjectEnvironmentBootstrapCapabilityTest {
  @Test
  fun projectsSharePinnedApplicationAndDisposeIndependently() {
    KotlinAnalysisTestSupport.prepareAnalysisPaths()
    KotlinAnalysisTestSupport.runAnalysis {
      val owner = Disposer.newDisposable("bootstrap-capability")
      try {
        val configuration = CompilerConfiguration().apply {
          put(CLIConfigurationKeys.INTELLIJ_PLUGIN_ROOT, KotlinAnalysisTestSupport.analysisApiJar())
        }
        val firstDisposable = Disposer.newDisposable("bootstrap-first-project")
        Disposer.register(owner, firstDisposable)
        val first = KotlinProjectEnvironmentBootstrap.createProjectEnvironment(firstDisposable, configuration)
        val secondDisposable = Disposer.newDisposable("bootstrap-second-project")
        Disposer.register(owner, secondDisposable)
        val second = KotlinProjectEnvironmentBootstrap.createProjectEnvironment(secondDisposable, configuration)
        val applicationEnvironment = first.environment
        val application = applicationEnvironment.application
        val documents = requireNotNull(application.getService(FileDocumentManager::class.java)) as LiveJavaFileDocumentManager
        val processor = requireNotNull(application.getService(DocumentCommitProcessor::class.java)) as LiveJavaDocumentCommitProcessor
        val installedServices = underApplicationLock {
          LiveJavaDocumentCommitServices.install(application).also {
            assertSame(it, LiveJavaDocumentCommitServices.install(application))
          }
        }

        assertSame(documents, installedServices.documents)
        assertSame(processor, installedServices.processor)
        assertSame(documents, FileDocumentManager.getInstance())
        assertSame(applicationEnvironment, second.environment)
        assertSame(application, ApplicationManager.getApplication())
        assertNotSame(first.project, second.project)

        Disposer.dispose(firstDisposable)
        assertTrue(first.project.isDisposed)
        assertFalse(second.project.isDisposed)
        assertFalse(application.isDisposed)
        assertNotNull(PsiManager.getInstance(second.project))

        Disposer.dispose(secondDisposable)
        assertTrue(second.project.isDisposed)
        assertFalse(application.isDisposed)
        assertSame(application, ApplicationManager.getApplication())

        val thirdDisposable = Disposer.newDisposable("bootstrap-third-project")
        Disposer.register(owner, thirdDisposable)
        val third = KotlinProjectEnvironmentBootstrap.createProjectEnvironment(thirdDisposable, configuration)
        assertSame(applicationEnvironment, third.environment)
        assertSame(documents, application.getService(FileDocumentManager::class.java))
        assertSame(processor, application.getService(DocumentCommitProcessor::class.java))
        assertSame(installedServices, underApplicationLock { LiveJavaDocumentCommitServices.install(application) })
        assertNotSame(first.project, third.project)
        assertNotSame(second.project, third.project)
        assertFalse(third.project.isDisposed)
        assertNotNull(PsiManager.getInstance(third.project))
      } finally {
        Disposer.dispose(owner)
      }
    }
  }

  @Test
  fun formatterThenLiveEnvironmentKeepsFormatterUsableAfterLiveClose() {
    KotlinAnalysisTestSupport.withWorkspace {
      KotlinAnalysisTestSupport.prepareAnalysisPaths()
      KotlinAnalysisTestSupport.runAnalysis {
        val pluginRoot = KotlinAnalysisTestSupport.analysisApiJar()
        val live = LiveAnalysisEnvironment(KotlinProjectClasspathProvider(workspace), pluginRoot)
        StandaloneJavaFormatter(pluginRoot).use { formatter ->
          try {
            val source = "class BootstrapSample{int value=1;}"
            val formatted = formatter.format(source)
            assertTrue(formatted.contains("int value = 1;"))
            val application = ApplicationManager.getApplication()

            val started = live.start()
            assertTrue(live.startFailure?.stackTraceToString() ?: live.startFailureReason, started)
            assertSame(application, ApplicationManager.getApplication())
            assertNotNull(PsiManager.getInstance(live.project))

            live.close()
            assertTrue(live.project.isDisposed)
            assertFalse(application.isDisposed)
            assertEquals(formatted, formatter.format(source))
          } finally {
            live.close()
          }
        }
      }
    }
  }

  @Test
  fun liveEnvironmentThenFormatterKeepsLiveProjectUsableAfterFormatterClose() {
    KotlinAnalysisTestSupport.withWorkspace {
      KotlinAnalysisTestSupport.prepareAnalysisPaths()
      KotlinAnalysisTestSupport.runAnalysis {
        val pluginRoot = KotlinAnalysisTestSupport.analysisApiJar()
        val live = LiveAnalysisEnvironment(KotlinProjectClasspathProvider(workspace), pluginRoot)
        try {
          val started = live.start()
          assertTrue(live.startFailure?.stackTraceToString() ?: live.startFailureReason, started)
          val application = ApplicationManager.getApplication()
          StandaloneJavaFormatter(pluginRoot).use { formatter ->
            val formatted = formatter.format("class BootstrapSample{int value=1;}")
            assertTrue(formatted.contains("int value = 1;"))
            assertSame(application, ApplicationManager.getApplication())
          }
          assertFalse(application.isDisposed)
          assertFalse(live.project.isDisposed)
          assertNotNull(PsiManager.getInstance(live.project))
        } finally {
          live.close()
        }
      }
    }
  }
}
