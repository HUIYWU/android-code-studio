package com.tom.rv2ide.language.services.kotlin.backend.analysis

import com.tom.rv2ide.app.BaseApplication
import com.tom.rv2ide.language.services.interop.JavaPsiInterop
import com.tom.rv2ide.language.services.java.diagnostics.JavaDiagnosticsInterop
import com.tom.rv2ide.language.services.java.interop.JavaPsiServiceInterop
import com.tom.rv2ide.language.services.kotlin.backend.analysis.environment.LiveJavaPsiProjectAccess
import com.tom.rv2ide.language.services.kotlin.backend.analysis.environment.analysisFailure
import com.tom.rv2ide.language.services.kotlin.backend.analysis.environment.analysisRead
import com.tom.rv2ide.language.services.kotlin.backend.analysis.environment.analysisWrite
import com.tom.rv2ide.language.services.kotlin.backend.analysis.services.LiveJavaFileDocumentManager
import com.tom.rv2ide.language.services.kotlin.classpath.KotlinProjectClasspathProvider
import com.tom.rv2ide.progress.ICancelChecker
import com.tom.rv2ide.projects.FileManager
import java.nio.file.Files
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import org.jetbrains.kotlin.com.intellij.openapi.application.ApplicationManager
import org.jetbrains.kotlin.com.intellij.openapi.fileEditor.FileDocumentManager
import org.jetbrains.kotlin.com.intellij.openapi.progress.ProgressManager
import org.jetbrains.kotlin.com.intellij.pom.PomModel
import org.jetbrains.kotlin.com.intellij.pom.PomModelAspect
import org.jetbrains.kotlin.com.intellij.pom.event.PomModelEvent
import org.jetbrains.kotlin.com.intellij.pom.event.PomModelListener
import org.jetbrains.kotlin.com.intellij.pom.tree.TreeAspect
import org.jetbrains.kotlin.com.intellij.psi.PsiDocumentManager
import org.jetbrains.kotlin.com.intellij.psi.impl.PsiDocumentManagerBase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = BaseApplication::class)
class SharedAnalysisWorkspaceOwnerTest {

  @Test
  fun leasesReuseTheEnvironmentAndFreshAcquireStartsAnother() {
    KotlinAnalysisTestSupport.withWorkspace {
      KotlinAnalysisTestSupport.prepareAnalysisPaths()
      val provider = KotlinProjectClasspathProvider(workspace)
      val pluginRoot = KotlinAnalysisTestSupport.analysisApiJar()
      val first = SharedAnalysisWorkspaceOwner.acquire(provider, pluginRoot, fresh = false)
      val firstEnvironment =
          requireNotNull(first.environment) {
            first.failureReason ?: "shared Analysis environment failed to start"
          }
      try {
        val second = SharedAnalysisWorkspaceOwner.acquire(provider, pluginRoot, fresh = false)
        try {
          assertSame(
              "a lease for the same workspace must reuse the environment",
              firstEnvironment,
              second.environment,
          )
        } finally {
          second.close()
        }
        val third = SharedAnalysisWorkspaceOwner.acquire(provider, pluginRoot, fresh = false)
        try {
          assertSame(
              "one released lease must keep the environment alive",
              firstEnvironment,
              third.environment,
          )
        } finally {
          third.close()
        }
        val fresh = SharedAnalysisWorkspaceOwner.acquire(provider, pluginRoot, fresh = true)
        try {
          assertNotSame(
              "a fresh acquire must create an independent environment",
              firstEnvironment,
              requireNotNull(fresh.environment) {
                fresh.failureReason ?: "fresh Analysis environment failed"
              },
          )
        } finally {
          fresh.close()
        }
      } finally {
        first.close()
      }
      val after = SharedAnalysisWorkspaceOwner.acquire(provider, pluginRoot, fresh = false)
      try {
        assertNotSame(
            "all leases released must close the previous environment",
            firstEnvironment,
            requireNotNull(after.environment) {
              after.failureReason ?: "replacement Analysis environment failed"
            },
        )
      } finally {
        after.close()
      }
    }
  }

  @Test
  fun rejectedJavaPublicationIsolatesTheEnvironmentForAllLeases() {
    KotlinAnalysisTestSupport.withWorkspace {
      val path = KotlinAnalysisTestSupport.fixturePath(
          "app/src/main/java/com/tom/rv2ide/testing/kotlinfixture/app/JavaInterop.java",
      )
      val disk = String(Files.readAllBytes(path), Charsets.UTF_8)
      val active = disk.replace("class JavaInterop", "class FailedPublicationInterop")
      openDocument(path, disk, version = 1, revision = 141L)
      try {
        KotlinAnalysisTestSupport.withRuntime(workspace) { runtime ->
          val provider = KotlinProjectClasspathProvider(workspace)
          val pluginRoot = KotlinAnalysisTestSupport.analysisApiJar()
          val extra = SharedAnalysisWorkspaceOwner.acquire(provider, pluginRoot, fresh = false)
          try {
            val environment = requireNotNull(extra.environment)
            val access = LiveJavaPsiProjectAccess(environment)
            val kotlinPath = KotlinAnalysisTestSupport.fixturePath(
                "library/src/main/java/com/tom/rv2ide/testing/kotlinfixture/library/LibraryApi.kt",
            )
            requireNotNull(environment.liveIndex.getCurrentKtFile(kotlinPath))
            KotlinAnalysisTestSupport.javaDocumentEvent(runtime, path)
            val file = requireNotNull(KotlinAnalysisTestSupport.runAnalysis {
              access.withCurrentJavaFile(path, 1, 141L, ICancelChecker.NOOP) { it }
            })
            val document = requireNotNull(FileDocumentManager.getInstance().getDocument(file.viewProvider.virtualFile))
            val generation = requireNotNull(JavaPsiServiceInterop.currentGeneration())
            val failure = RejectedExecutionException("Java publication rejected")
            runtime.configureCompletionScheduler { throw failure }
            changeDocument(path, disk, active, version = 2, revision = 142L)
            val event = JavaDocumentEvent(JavaDocumentEvent.Kind.CHANGE, path, FileManager.getActiveDocumentSnapshot(path))
            val stage = KotlinAnalysisTestSupport.runAnalysis { runtime.onJavaDocumentEvent(event, ICancelChecker.NOOP) }
            val reported = runCatching { KotlinAnalysisTestSupport.awaitStage(stage) }.exceptionOrNull()
            assertSame(failure, reported?.cause)
            assertSame(failure, environment.project.analysisFailure)
            assertFalse(environment.isAvailable)
            assertTrue(PsiDocumentManager.getInstance(environment.project).isCommitted(document))
            assertEquals(active, file.text)
            assertEquals(disk, String(Files.readAllBytes(path), Charsets.UTF_8))
            val queryFailure = KotlinAnalysisTestSupport.runAnalysis {
              runCatching { access.withCurrentJavaFile(path, 2, 142L, ICancelChecker.NOOP) { true } }.exceptionOrNull()
            }
            assertTrue(queryFailure is IllegalStateException)
            assertSame(failure, queryFailure?.cause)
            val metadataFailure = KotlinAnalysisTestSupport.runAnalysis {
              runCatching { environment.javaPsiResolver.metadataRevision() }.exceptionOrNull()
            }
            assertSame(failure, metadataFailure?.cause)
            val kotlinFailure = KotlinAnalysisTestSupport.runAnalysis {
              runCatching { runtime.analyze(kotlinPath, null, ICancelChecker.NOOP) }.exceptionOrNull()
            }
            assertTrue(kotlinFailure is IllegalStateException)
            assertSame(failure, kotlinFailure?.cause)
            assertFalse(JavaPsiInterop.isAvailable())
            assertFalse(JavaPsiServiceInterop.isAvailable())
            assertFalse(JavaPsiServiceInterop.isCurrentGeneration(generation))
            assertNull(JavaDiagnosticsInterop.currentGeneration())
            runtime.close()
            val replacement = SharedAnalysisWorkspaceOwner.acquire(provider, pluginRoot, fresh = false)
            try {
              assertNotSame(environment, requireNotNull(replacement.environment))
              assertTrue(JavaPsiInterop.isAvailable())
              assertTrue(JavaPsiServiceInterop.isAvailable())
              assertTrue(JavaDiagnosticsInterop.currentGeneration() != null)
              extra.close()
              assertTrue(JavaPsiInterop.isAvailable())
              assertTrue(JavaPsiServiceInterop.isAvailable())
              assertTrue(JavaDiagnosticsInterop.currentGeneration() != null)
            } finally {
              replacement.close()
            }
          } finally {
            extra.close()
          }
        }
      } finally {
        closeDocument(path)
      }
    }
  }

  @Test
  fun javaCommitFailureAfterAstApplicationIsolatesSharedLeasesAndReleasesBindings() {
    KotlinAnalysisTestSupport.withWorkspace {
      val path = KotlinAnalysisTestSupport.fixturePath(
          "app/src/main/java/com/tom/rv2ide/testing/kotlinfixture/app/JavaInterop.java",
      )
      val disk = String(Files.readAllBytes(path), Charsets.UTF_8)
      val target = disk.replace("class JavaInterop", "class FailedCommitInterop")
      openDocument(path, disk, version = 1, revision = 151L)
      try {
        KotlinAnalysisTestSupport.withRuntime(workspace) { runtime ->
          val extra = SharedAnalysisWorkspaceOwner.acquire(
              KotlinProjectClasspathProvider(workspace), KotlinAnalysisTestSupport.analysisApiJar(), fresh = false,
          )
          try {
            val environment = requireNotNull(extra.environment)
            val project = environment.project
            val access = LiveJavaPsiProjectAccess(environment)
            val kotlinPath = KotlinAnalysisTestSupport.fixturePath(
                "library/src/main/java/com/tom/rv2ide/testing/kotlinfixture/library/LibraryApi.kt",
            )
            requireNotNull(environment.liveIndex.getCurrentKtFile(kotlinPath))
            KotlinAnalysisTestSupport.javaDocumentEvent(runtime, path)
            val file = requireNotNull(KotlinAnalysisTestSupport.runAnalysis {
              access.withCurrentJavaFile(path, 1, 151L, ICancelChecker.NOOP) { it }
            })
            val documents = FileDocumentManager.getInstance() as LiveJavaFileDocumentManager
            val document = requireNotNull(documents.getDocument(file.viewProvider.virtualFile))
            val manager = PsiDocumentManager.getInstance(project) as PsiDocumentManagerBase
            val failure = IllegalStateException("Java POM transaction failed after AST application")
            val applications = AtomicInteger()
            val appliedText = AtomicReference<String>()
            val committedText = AtomicReference<String>()
            val commitContext = AtomicReference<Boolean>()
            val publications = AtomicInteger()
            runtime.configureCompletionScheduler {
              publications.incrementAndGet()
              error("The failed commit reached host publication")
            }
            val model = project.getService(PomModel::class.java)
            val listener = object : PomModelListener {
              override fun isAspectChangeInteresting(aspect: PomModelAspect): Boolean = aspect is TreeAspect

              override fun modelChanged(event: PomModelEvent) {
                if (!manager.isCommitInProgress) return
                applications.incrementAndGet()
                appliedText.set(file.text)
                committedText.set(manager.getLastCommittedText(document).toString())
                commitContext.set(
                    ApplicationManager.getApplication().isDispatchThread &&
                        ProgressManager.getInstance().isInNonCancelableSection,
                )
                throw failure
              }
            }
            model.addModelListener(listener)
            try {
              changeDocument(path, disk, target, version = 2, revision = 152L)
              val event = JavaDocumentEvent(
                  JavaDocumentEvent.Kind.CHANGE, path, FileManager.getActiveDocumentSnapshot(path),
              )
              val stage = KotlinAnalysisTestSupport.runAnalysis {
                runtime.onJavaDocumentEvent(event, ICancelChecker.NOOP)
              }
              val reported = runCatching { KotlinAnalysisTestSupport.awaitStage(stage) }.exceptionOrNull()
              assertTrue("the failed event must retain the injected cause", generateSequence(reported) { it.cause }.any { it === failure })
              assertEquals(1, applications.get())
              assertEquals(target, appliedText.get())
              assertEquals(disk, committedText.get())
              assertEquals(true, commitContext.get())
              assertEquals(0, publications.get())
              assertEquals(target, document.text)
              assertEquals(disk, String(Files.readAllBytes(path), Charsets.UTF_8))
              assertSame(failure, project.analysisFailure)
              assertFalse(environment.isAvailable)
              val names = environment.javaSourceIndex.classesInPackage(
                  ":app", "com.tom.rv2ide.testing.kotlinfixture.app",
              ).map { it.simpleName }
              assertTrue("JavaInterop" in names)
              assertFalse("FailedCommitInterop" in names)
              val queryFailure = KotlinAnalysisTestSupport.runAnalysis {
                runCatching { access.withCurrentJavaFile(path, 2, 152L, ICancelChecker.NOOP) { true } }.exceptionOrNull()
              }
              assertTrue(queryFailure is IllegalStateException)
              assertSame(failure, queryFailure?.cause)
              val metadataFailure = KotlinAnalysisTestSupport.runAnalysis {
                runCatching { environment.javaPsiResolver.metadataRevision() }.exceptionOrNull()
              }
              assertSame(failure, metadataFailure?.cause)
              val kotlinFailure = KotlinAnalysisTestSupport.runAnalysis {
                runCatching { runtime.analyze(kotlinPath, null, ICancelChecker.NOOP) }.exceptionOrNull()
              }
              assertSame(failure, kotlinFailure?.cause)
              var entered = false
              val readFailure = runCatching { project.analysisRead { entered = true } }.exceptionOrNull()
              val writeFailure = runCatching { project.analysisWrite { entered = true } }.exceptionOrNull()
              assertFalse(entered)
              assertSame(failure, readFailure?.cause)
              assertSame(failure, writeFailure?.cause)
              assertFalse(JavaPsiInterop.isAvailable())
              assertFalse(JavaPsiServiceInterop.isAvailable())
              assertNull(JavaDiagnosticsInterop.currentGeneration())
            } finally {
              model.removeModelListener(listener)
            }
            runtime.close()
            assertFalse("the extra lease must retain the failed project until release", project.isDisposed)
            extra.close()
            assertTrue(project.isDisposed)
            assertNull(documents.getManagedFile(project, document))
          } finally {
            extra.close()
          }
        }
      } finally {
        closeDocument(path)
      }
    }
  }

  @Test
  fun runtimeCloseKeepsTheEnvironmentForAnotherLease() {
    KotlinAnalysisTestSupport.withWorkspace {
      KotlinAnalysisTestSupport.prepareAnalysisPaths()
      val provider = KotlinProjectClasspathProvider(workspace)
      val pluginRoot = KotlinAnalysisTestSupport.analysisApiJar()
      val runtime = KotlinStandaloneAnalysisRuntime(provider, pluginRoot)
      assertTrue("Kotlin Analysis runtime must start", runtime.start())
      val extra = SharedAnalysisWorkspaceOwner.acquire(provider, pluginRoot, fresh = false)
      try {
        val environment =
            requireNotNull(extra.environment) {
              extra.failureReason ?: "shared Analysis environment failed to start"
            }
        runtime.close()
        val afterClose = SharedAnalysisWorkspaceOwner.acquire(provider, pluginRoot, fresh = false)
        try {
          assertSame(
              "closing the Kotlin runtime must keep the environment leased by Java",
              environment,
              afterClose.environment,
          )
          assertTrue(
              "Java interop must stay registered while a lease remains",
              JavaPsiInterop.kotlinTopLevelTypesStamp().resolverGeneration > 0L,
          )
        } finally {
          afterClose.close()
        }
      } finally {
        extra.close()
      }
    }
  }
}