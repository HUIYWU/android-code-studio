package com.tom.rv2ide.language.services.kotlin.backend.analysis

import android.os.Looper
import com.tom.rv2ide.app.BaseApplication
import com.tom.rv2ide.language.services.kotlin.backend.analysis.environment.KotlinProjectEnvironmentBootstrap
import com.tom.rv2ide.language.services.kotlin.backend.analysis.environment.analysisWrite
import com.tom.rv2ide.language.services.kotlin.backend.analysis.environment.installAnalysisProjectLock
import com.tom.rv2ide.language.services.kotlin.backend.analysis.registrar.AnalysisPsiReparseCodeStyleManager
import com.tom.rv2ide.language.services.kotlin.backend.analysis.scheduler.AnalysisApiGuard
import com.tom.rv2ide.language.services.kotlin.backend.analysis.services.LiveJavaDocumentCommitProcessor
import com.tom.rv2ide.language.services.kotlin.backend.analysis.services.LiveJavaFileDocumentManager
import com.tom.rv2ide.language.services.kotlin.backend.analysis.services.LiveJavaFileDocumentManager.CommitSession
import com.tom.rv2ide.progress.ICancelChecker
import java.util.ArrayDeque
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Future
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import org.jetbrains.kotlin.K1Deprecation
import org.jetbrains.kotlin.cli.common.CLIConfigurationKeys
import org.jetbrains.kotlin.cli.jvm.compiler.KotlinCoreEnvironment
import org.jetbrains.kotlin.com.intellij.core.CoreApplicationEnvironment
import org.jetbrains.kotlin.com.intellij.lang.java.JavaLanguage
import org.jetbrains.kotlin.com.intellij.mock.MockProject
import org.jetbrains.kotlin.com.intellij.openapi.Disposable
import org.jetbrains.kotlin.com.intellij.openapi.application.ModalityState
import org.jetbrains.kotlin.com.intellij.openapi.command.CommandProcessor
import org.jetbrains.kotlin.com.intellij.openapi.editor.Document
import org.jetbrains.kotlin.com.intellij.openapi.editor.impl.DocumentWriteAccessGuard
import org.jetbrains.kotlin.com.intellij.openapi.fileEditor.FileDocumentManager
import org.jetbrains.kotlin.com.intellij.openapi.progress.ProcessCanceledException
import org.jetbrains.kotlin.com.intellij.openapi.progress.ProgressManager
import org.jetbrains.kotlin.com.intellij.openapi.progress.util.ProgressIndicatorBase
import org.jetbrains.kotlin.com.intellij.openapi.util.Disposer
import org.jetbrains.kotlin.com.intellij.pom.PomModel
import org.jetbrains.kotlin.com.intellij.pom.PomModelAspect
import org.jetbrains.kotlin.com.intellij.pom.core.impl.PomModelImpl
import org.jetbrains.kotlin.com.intellij.pom.event.PomModelEvent
import org.jetbrains.kotlin.com.intellij.pom.event.PomModelListener
import org.jetbrains.kotlin.com.intellij.pom.tree.TreeAspect
import org.jetbrains.kotlin.com.intellij.psi.PsiDocumentManager
import org.jetbrains.kotlin.com.intellij.psi.PsiFileFactory
import org.jetbrains.kotlin.com.intellij.psi.PsiJavaFile
import org.jetbrains.kotlin.com.intellij.psi.PsiManager
import org.jetbrains.kotlin.com.intellij.psi.PsiTreeChangeListener
import org.jetbrains.kotlin.com.intellij.psi.SmartPointerManager
import org.jetbrains.kotlin.com.intellij.psi.codeStyle.CodeStyleManager
import org.jetbrains.kotlin.com.intellij.psi.impl.BlockSupportImpl
import org.jetbrains.kotlin.com.intellij.psi.impl.DocumentCommitProcessor
import org.jetbrains.kotlin.com.intellij.psi.impl.PsiDocumentManagerBase
import org.jetbrains.kotlin.com.intellij.psi.impl.PsiManagerImpl
import org.jetbrains.kotlin.com.intellij.psi.impl.PsiTreeChangePreprocessor
import org.jetbrains.kotlin.com.intellij.psi.impl.file.impl.FileManagerImpl
import org.jetbrains.kotlin.com.intellij.psi.text.BlockSupport
import org.jetbrains.kotlin.config.CompilerConfiguration
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

@OptIn(K1Deprecation::class)
@RunWith(RobolectricTestRunner::class)
@Config(application = BaseApplication::class)
@LooperMode(LooperMode.Mode.PAUSED)
class LiveJavaDocumentCommitProcessorCapabilityTest {
  @Test
  fun commitDocumentAppliesDiffAndFinishesOfficialStateAndPointers() = withFixture {
    val original = file.text
    val provider = file.viewProvider
    val virtualFile = provider.virtualFile
    val stable = file.classes.single().fields.single { it.name == "stable" }
    val stableOffset = stable.textRange.startOffset
    val pointer = SmartPointerManager.getInstance(project).createSmartPsiElementPointer(stable)
    var callbacks = 0
    var treeEvents = 0
    var insideCommitAndNonCancelable = true
    project.getService(PomModel::class.java).addModelListener(object : PomModelListener {
      override fun isAspectChangeInteresting(aspect: PomModelAspect): Boolean = aspect is TreeAspect

      override fun modelChanged(event: PomModelEvent) {
        treeEvents++
        insideCommitAndNonCancelable = insideCommitAndNonCancelable &&
            manager.isCommitInProgress && ProgressManager.getInstance().isInNonCancelableSection
      }
    }, project)
    val offset = original.indexOf("1;")
    val target = original.replace("1;", "200;")
    edit(offset, offset + 1, "200")
    assertEquals(original, file.text)
    assertEquals(target, document.text)
    assertEquals(original, manager.getLastCommittedText(document).toString())
    assertFalse(manager.isCommitted(document))
    assertEquals(1, manager.getEventsSinceCommit(document).size)
    manager.addRunOnCommit(document) {
      assertTrue(application.isDispatchThread)
      assertTrue(manager.isCommitted(document))
      assertTrue(manager.getEventsSinceCommit(document).isEmpty())
      assertEquals(target, file.text)
      callbacks++
    }

    commit()
    assertCommitted(target)
    assertSame(provider, file.viewProvider)
    assertSame(virtualFile, file.viewProvider.virtualFile)
    assertSame(document, documents.getCachedDocument(virtualFile))
    val relocated = requireNotNull(pointer.element)
    assertEquals("stable", relocated.name)
    assertEquals(stableOffset + 2, relocated.textRange.startOffset)
    assertTrue(treeEvents > 0)
    assertTrue(insideCommitAndNonCancelable)
    assertEquals(1, callbacks)
    drain()
    assertEquals(1, callbacks)
  }

  @Test
  fun queuedEditsCoalesceAndCommitLatestDocumentOnce() = withFixture {
    val original = file.text
    val offset = original.indexOf("1;")
    var callbacks = 0
    var applications = 0
    project.getService(PomModel::class.java).addModelListener(object : PomModelListener {
      override fun isAspectChangeInteresting(aspect: PomModelAspect): Boolean = aspect is TreeAspect

      override fun modelChanged(event: PomModelEvent) {
        applications++
      }
    }, project)
    manager.addRunOnCommit(document) { callbacks++ }
    edit(offset, offset + 1, "2")
    edit(offset, offset + 1, "345")
    assertEquals(2, manager.getEventsSinceCommit(document).size)
    assertEquals(original, file.text)
    assertEquals(0, callbacks)
    awaitCommit()
    assertCommitted(original.replace("1;", "345;"))
    assertEquals(1, callbacks)
    assertEquals(1, applications)
    drain()
    assertEquals(1, callbacks)
    assertEquals(1, applications)
  }

  @Test
  fun revertedEditsFinishWithoutTreeMutationAndBulkFinishCommits() = withFixture {
    val original = file.text
    val root = file.node
    val offset = original.indexOf("1;")
    edit(offset, offset + 1, "2")
    edit(offset, offset + 1, "1")
    assertFalse(manager.isCommitted(document))
    commit()
    assertCommitted(original)
    assertSame(root, file.node)
    write { document.setInBulkUpdate(true) }
    edit(offset, offset + 1, "99")
    assertEquals(true, document.getUserData(BlockSupport.DO_NOT_REPARSE_INCREMENTALLY))
    drain()
    assertEquals(original, file.text)
    assertFalse(manager.isCommitted(document))
    write { document.setInBulkUpdate(false) }
    awaitCommit()
    assertCommitted(original.replace("1;", "99;"))
    assertNull(document.getUserData(BlockSupport.DO_NOT_REPARSE_INCREMENTALLY))
    assertNull(file.getUserData(BlockSupport.DO_NOT_REPARSE_INCREMENTALLY))
  }

  @Test
  fun cancellationBeforeApplicationKeepsOldPsiAndEvents() = withFixture {
    val original = file.text
    val offset = original.indexOf("1;")
    edit(offset, offset + 1, "6")
    val indicator = ProgressIndicatorBase()
    val failure = runCatching {
      ProgressManager.getInstance().runProcess(Runnable {
        indicator.cancel()
        commit()
      }, indicator)
    }.exceptionOrNull()
    assertTrue(failure.toString(), failure is ProcessCanceledException)
    assertEquals(original, file.text)
    assertFalse(manager.isCommitted(document))
    assertEquals(original, manager.getLastCommittedText(document).toString())
    assertEquals(1, manager.getEventsSinceCommit(document).size)
    commit()
    assertCommitted(original.replace("1;", "6;"))
    drain()
  }

  @Test
  fun closingProjectDropsSessionAndPendingWork() = withFixture {
    val offset = file.text.indexOf("1;")
    var callbacks = 0
    manager.addRunOnCommit(document) { callbacks++ }
    edit(offset, offset + 1, "8")
    Disposer.dispose(projectOwner)
    drain()
    assertEquals(0, callbacks)
    assertNull(documents.getManagedFile(project, document))
  }

  @Test
  fun closingSessionCommitsAndReleasesDocumentBinding() = withFixture {
    assertSame(session, documents.openCommitSession(file))
    val original = file.text
    val offset = original.indexOf("1;")
    edit(offset, offset + 1, "9")
    assertFalse(manager.isCommitted(document))
    assertEquals(1, manager.getEventsSinceCommit(document).size)
    session.close()
    assertCommitted(original.replace("1;", "9;"))
    assertNull(documents.getManagedFile(project, document))
    assertTrue(runCatching { session.close() }.isSuccess)
  }

  @Test
  fun closingSessionDuringBulkUpdateFailsAndKeepsSessionActive() = withFixture {
    val original = file.text
    val offset = original.indexOf("1;")
    write { document.setInBulkUpdate(true) }
    edit(offset, offset + 1, "11")
    val failure = runCatching { session.close() }.exceptionOrNull()
    assertTrue(failure.toString(), failure is IllegalStateException)
    assertEquals(original, manager.getLastCommittedText(document).toString())
    assertEquals(1, manager.getEventsSinceCommit(document).size)
    write { document.setInBulkUpdate(false) }
    awaitCommit()
    assertCommitted(original.replace("1;", "11;"))
    session.close()
    assertTrue(manager.isCommitted(document))
  }

  @Test
  fun revisionSessionCommitsMonotonicTextOnSameDocument() = withFixture {
    val original = file.text
    val provider = file.viewProvider
    val virtualFile = provider.virtualFile
    val revisions = session.openRevisionSession(10L)
    val first = original.replace("1;", "21;")
    revisions.apply(11L, first)
    awaitCommit()
    assertCommitted(first)
    assertSame(provider, file.viewProvider)
    assertSame(virtualFile, file.viewProvider.virtualFile)
    assertSame(document, documents.getDocument(virtualFile))

    revisions.apply(11L, first)
    assertCommitted(first)
    val second = first.replace("21;", "321;")
    revisions.apply(12L, second)
    awaitCommit()
    assertCommitted(second)
    assertSame(provider, file.viewProvider)
    assertSame(virtualFile, file.viewProvider.virtualFile)

    revisions.close()
    session.close()
  }

  @Test
  fun revisionSessionRejectsStaleAndConflictingRevisionWithoutChangingCommittedText() = withFixture {
    val original = file.text
    val revisions = session.openRevisionSession(20L)
    val target = original.replace("1;", "8;")
    revisions.apply(21L, target)
    awaitCommit()
    assertCommitted(target)

    val stale = runCatching { revisions.apply(20L, original) }.exceptionOrNull()
    assertTrue(stale.toString(), stale is IllegalStateException)
    assertCommitted(target)
    val conflicting = runCatching { revisions.apply(21L, original) }.exceptionOrNull()
    assertTrue(conflicting.toString(), conflicting is IllegalStateException)
    assertCommitted(target)

    revisions.close()
    session.close()
  }

  @Test
  fun asynchronousPreparationLeavesPsiUnchangedUntilEdtFinish() = withFixture {
    withControlledAsync { isolated, background ->
      val original = file.text
      val provider = file.viewProvider
      val virtualFile = provider.virtualFile
      val stable = file.classes.single().fields.single { it.name == "stable" }
      val stableOffset = stable.textRange.startOffset
      val pointer = SmartPointerManager.getInstance(project).createSmartPsiElementPointer(stable)
      val target = original.replace("1;", "200;")
      var callbacks = 0
      var applications = 0
      project.getService(PomModel::class.java).addModelListener(object : PomModelListener {
        override fun isAspectChangeInteresting(aspect: PomModelAspect): Boolean = aspect is TreeAspect

        override fun modelChanged(event: PomModelEvent) {
          assertTrue(application.isDispatchThread)
          assertTrue(manager.isCommitInProgress)
          assertTrue(ProgressManager.getInstance().isInNonCancelableSection)
          applications++
        }
      }, project)
      manager.addRunOnCommit(document) {
        assertTrue(application.isDispatchThread)
        assertCommitted(target)
        callbacks++
      }
      val offset = original.indexOf("1;")
      edit(offset, offset + 1, "200")
      enqueue(isolated)
      drain()
      assertEquals(1, background.size)
      background.runNext()
      assertEquals(original, file.text)
      assertEquals(original, manager.getLastCommittedText(document).toString())
      assertFalse(manager.isCommitted(document))
      assertEquals(0, callbacks)
      assertEquals(0, applications)

      drain()
      assertCommitted(target)
      assertSame(provider, file.viewProvider)
      assertSame(virtualFile, file.viewProvider.virtualFile)
      assertSame(document, documents.getCachedDocument(virtualFile))
      assertEquals(stableOffset + 2, requireNotNull(pointer.element).textRange.startOffset)
      assertEquals(1, callbacks)
      assertEquals(1, applications)
      assertEquals(0, background.size)
    }
  }

  @Test
  fun asynchronousCompletionDiscardsPreparedDiffAfterAnotherEdit() = withFixture {
    withControlledAsync { isolated, background ->
      val original = file.text
      val offset = original.indexOf("1;")
      var callbacks = 0
      manager.addRunOnCommit(document) { callbacks++ }
      edit(offset, offset + 1, "2")
      enqueue(isolated)
      drain()
      background.runNext()
      edit(offset, offset + 1, "345")
      enqueue(isolated)

      drain()
      assertEquals(original, file.text)
      assertEquals(original, manager.getLastCommittedText(document).toString())
      assertEquals(2, manager.getEventsSinceCommit(document).size)
      assertFalse(manager.isCommitted(document))
      assertEquals(0, callbacks)
      assertEquals(1, background.size)
      background.runNext()
      drain()
      assertCommitted(original.replace("1;", "345;"))
      assertEquals(1, callbacks)
      assertEquals(0, background.size)
    }
  }

  @Test
  fun synchronousCommitSupersedesPreparedAsynchronousDiff() = withFixture {
    withControlledAsync { isolated, background ->
      val original = file.text
      val offset = original.indexOf("1;")
      var callbacks = 0
      var applications = 0
      manager.addRunOnCommit(document) { callbacks++ }
      project.getService(PomModel::class.java).addModelListener(object : PomModelListener {
        override fun isAspectChangeInteresting(aspect: PomModelAspect): Boolean = aspect is TreeAspect

        override fun modelChanged(event: PomModelEvent) {
          applications++
        }
      }, project)
      edit(offset, offset + 1, "8")
      enqueue(isolated)
      drain()
      background.runNext()
      write { isolated.commitSynchronously(document, project, file) }
      assertCommitted(original.replace("1;", "8;"))
      assertEquals(1, callbacks)
      assertEquals(1, applications)
      drain()
      assertCommitted(original.replace("1;", "8;"))
      assertEquals(1, callbacks)
      assertEquals(1, applications)
      assertEquals(0, background.size)
    }
  }

  @Test
  fun afterCommitEditSchedulesAnotherAsynchronousPreparation() = withFixture {
    withControlledAsync { isolated, background ->
      val original = file.text
      val offset = original.indexOf("1;")
      val first = original.replace("1;", "2;")
      val second = original.replace("1;", "345;")
      var callbacks = 0
      manager.addRunOnCommit(document) {
        assertCommitted(first)
        callbacks++
        edit(offset, offset + 1, "345")
        manager.addRunOnCommit(document) {
          assertCommitted(second)
          callbacks++
        }
        enqueue(isolated)
      }
      edit(offset, offset + 1, "2")
      enqueue(isolated)
      drain()
      background.runNext()
      drain()
      assertEquals(first, file.text)
      assertEquals(first, manager.getLastCommittedText(document).toString())
      assertEquals(second, document.text)
      assertFalse(manager.isCommitted(document))
      assertEquals(1, manager.getEventsSinceCommit(document).size)
      assertEquals(1, callbacks)
      assertEquals(1, background.size)

      background.runNext()
      drain()
      assertCommitted(second)
      assertEquals(2, callbacks)
      assertEquals(0, background.size)
    }
  }

  @Test
  fun projectDisposalDropsPreparedAsynchronousCompletion() = withFixture {
    withControlledAsync { isolated, background ->
      val original = file.text
      val offset = original.indexOf("1;")
      var callbacks = 0
      var applications = 0
      manager.addRunOnCommit(document) { callbacks++ }
      project.getService(PomModel::class.java).addModelListener(object : PomModelListener {
        override fun isAspectChangeInteresting(aspect: PomModelAspect): Boolean = aspect is TreeAspect

        override fun modelChanged(event: PomModelEvent) {
          applications++
        }
      }, project)
      edit(offset, offset + 1, "9")
      enqueue(isolated)
      drain()
      background.runNext()
      assertEquals(original, file.text)
      Disposer.dispose(projectOwner)
      drain()
      assertEquals(0, callbacks)
      assertEquals(0, applications)
      assertNull(documents.getManagedFile(project, document))
      assertEquals(0, background.size)
    }
  }

  @Test
  fun disposedIsolatedProcessorDropsPendingWorkAndSharedSessionRemainsUsable() = withFixture {
    val isolated = LiveJavaDocumentCommitProcessor(documents)
    val original = file.text
    val offset = original.indexOf("1;")
    val automaticCommit = Disposer.newDisposable("isolated-processor-automatic-commit")
    Disposer.register(projectOwner, automaticCommit)
    Disposer.register(projectOwner, isolated)
    manager.disableBackgroundCommit(automaticCommit)
    var callbacks = 0
    manager.addRunOnCommit(document) { callbacks++ }
    edit(offset, offset + 1, "7")
    isolated.commitAsynchronously(
        project, manager, document, "dispose-before-dispatch", ModalityState.defaultModalityState(),
        manager.getCachedViewProviders(document),
    )
    Disposer.dispose(isolated)
    drain()
    assertEquals(0, callbacks)
    assertEquals(original, file.text)
    assertFalse(manager.isCommitted(document))
    assertEquals(original, manager.getLastCommittedText(document).toString())
    assertEquals(1, manager.getEventsSinceCommit(document).size)
    Disposer.dispose(automaticCommit)
    assertSame(processor, application.getService(DocumentCommitProcessor::class.java))
    commit()
    assertCommitted(original.replace("1;", "7;"))
    assertEquals(1, callbacks)
    drain()
    assertEquals(1, callbacks)
  }

  @Test
  fun rejectsBackgroundCommitAndUnregisteredDocument() = withFixture {
    val original = file.text
    val offset = original.indexOf("1;")
    edit(offset, offset + 1, "4")
    val failure = AtomicReference<Throwable?>()
    val thread = Thread {
      failure.set(runCatching { processor.commitSynchronously(document, project, file) }.exceptionOrNull())
    }
    thread.start()
    thread.join()
    assertNotNull(failure.get())
    assertEquals(original, file.text)
    assertFalse(manager.isCommitted(document))
    val other = createFile(project, "Unregistered.java", "class Unregistered {}")
    val otherDocument = requireNotNull(documents.getDocument(other.viewProvider.virtualFile))
    val rejected = runCatching { processor.commitSynchronously(otherDocument, project, other) }.exceptionOrNull()
    assertTrue(rejected.toString(), rejected is IllegalStateException)
    commit()
    assertCommitted(original.replace("1;", "4;"))
    drain()
  }

  private class ControlledBackground {
    private val tasks = ArrayDeque<FutureTask<Unit>>()
    val size get() = tasks.size

    fun submit(action: Runnable): Future<*> = FutureTask(action, Unit).also(tasks::addLast)

    fun runNext() {
      val task = tasks.removeFirst()
      val thread = Thread(task, "java-commit-preparation-probe").apply { isDaemon = true }
      thread.start()
      thread.join(10_000L)
      assertFalse("background preparation did not finish", thread.isAlive)
      task.get()
    }
  }

  private class Fixture(
      val project: MockProject,
      val projectOwner: Disposable,
      val documents: LiveJavaFileDocumentManager,
      val processor: LiveJavaDocumentCommitProcessor,
      val session: CommitSession,
      val file: PsiJavaFile,
      val document: Document,
  ) {
    val application get() = org.jetbrains.kotlin.com.intellij.openapi.application.ApplicationManager.getApplication()
    val manager get() = PsiDocumentManager.getInstance(project) as PsiDocumentManagerBase

    fun write(action: () -> Unit) = AnalysisApiGuard.withAccess(ICancelChecker.NOOP) {
      application.runWriteAction { project.analysisWrite(action) }
    }

    fun edit(start: Int, end: Int, replacement: String) = write {
      CommandProcessor.getInstance().runUndoTransparentAction { document.replaceString(start, end, replacement) }
    }

    fun commit() = write { manager.commitDocument(document) }

    fun drain() = shadowOf(Looper.getMainLooper()).idle()

    fun awaitCommit() {
      if (manager.isCommitted(document)) return
      val committed = CountDownLatch(1)
      manager.addRunOnCommit(document) { committed.countDown() }
      val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10L)
      while (committed.count > 0L && System.nanoTime() < deadline) {
        drain()
        committed.await(5L, TimeUnit.MILLISECONDS)
      }
      assertEquals("asynchronous commit did not finish", 0L, committed.count)
    }

    fun enqueue(isolated: LiveJavaDocumentCommitProcessor) {
      isolated.commitAsynchronously(
          project, manager, document, "controlled-async", ModalityState.defaultModalityState(),
          manager.getCachedViewProviders(document),
      )
    }

    fun withControlledAsync(action: (LiveJavaDocumentCommitProcessor, ControlledBackground) -> Unit) {
      val automaticCommit = Disposer.newDisposable("controlled-java-automatic-commit")
      Disposer.register(projectOwner, automaticCommit)
      manager.disableBackgroundCommit(automaticCommit)
      val background = ControlledBackground()
      val isolated = LiveJavaDocumentCommitProcessor(documents, background::submit)
      Disposer.register(projectOwner, isolated)
      try {
        action(isolated, background)
      } finally {
        Disposer.dispose(isolated)
        Disposer.dispose(automaticCommit)
        drain()
      }
    }

    fun assertCommitted(expected: String) {
      assertEquals(expected, document.text)
      assertEquals(expected, file.text)
      assertEquals(expected, file.viewProvider.contents.toString())
      assertEquals(expected, manager.getLastCommittedText(document).toString())
      assertTrue(manager.isCommitted(document))
      assertTrue(manager.getEventsSinceCommit(document).isEmpty())
      assertFalse(manager.isCommitInProgress)
    }
  }

  private fun withFixture(action: Fixture.() -> Unit) {
    KotlinAnalysisTestSupport.prepareAnalysisPaths()
    val owner = Disposer.newDisposable("java-commit-processor-capability")
    try {
      val configuration = CompilerConfiguration().apply {
        put(CLIConfigurationKeys.INTELLIJ_PLUGIN_ROOT, KotlinAnalysisTestSupport.analysisApiJar())
      }
      val application = KotlinProjectEnvironmentBootstrap.createProjectEnvironment(owner, configuration).environment.application
      val documents = requireNotNull(application.getService(FileDocumentManager::class.java)) as LiveJavaFileDocumentManager
      val processor = requireNotNull(application.getService(DocumentCommitProcessor::class.java)) as LiveJavaDocumentCommitProcessor
      assertSame(documents, FileDocumentManager.getInstance())
      CoreApplicationEnvironment.registerExtensionPoint(
          application.extensionArea, DocumentWriteAccessGuard.EP_NAME, DocumentWriteAccessGuard::class.java,
      )
      val projectOwner = Disposer.newDisposable("java-commit-target-project")
      Disposer.register(owner, projectOwner)
      val project = KotlinProjectEnvironmentBootstrap.createProjectEnvironment(projectOwner, configuration).project
      project.installAnalysisProjectLock()
      KotlinCoreEnvironment.registerProjectExtensionPoints(project.extensionArea)
      CoreApplicationEnvironment.registerExtensionPoint(
          project.extensionArea, PsiTreeChangeListener.EP.name, PsiTreeChangeListener::class.java,
      )
      assertTrue(project.extensionArea.hasExtensionPoint(PsiTreeChangePreprocessor.EP.name))
      assertTrue(project.extensionArea.hasExtensionPoint(PsiTreeChangeListener.EP.name))
      project.registerService(TreeAspect::class.java)
      project.registerService(PomModel::class.java, PomModelImpl::class.java)
      project.registerService(BlockSupport::class.java, BlockSupportImpl::class.java)
      project.registerService(CodeStyleManager::class.java, AnalysisPsiReparseCodeStyleManager(project))
      val file = createFile(project, "CommitProbe.java", "class CommitProbe { int value = 1; int stable = 5; }")
      val session = documents.openCommitSession(file)
      val document = requireNotNull(documents.getDocument(file.viewProvider.virtualFile))
      val manager = PsiDocumentManager.getInstance(project) as PsiDocumentManagerBase
      assertTrue(manager.isCommitted(document))
      assertSame(file.viewProvider, manager.getCachedViewProviders(document).single())
      assertSame(documents, application.getService(FileDocumentManager::class.java))
      assertSame(processor, application.getService(DocumentCommitProcessor::class.java))
      Fixture(project, projectOwner, documents, processor, session, file, document).action()
    } finally {
      try {
        Disposer.dispose(owner)
      } finally {
        shadowOf(Looper.getMainLooper()).idle()
      }
    }
  }

  private fun createFile(project: MockProject, name: String, text: String): PsiJavaFile {
    val file = PsiFileFactory.getInstance(project).createFileFromText(name, JavaLanguage.INSTANCE, text, true, false) as PsiJavaFile
    val files = (PsiManager.getInstance(project) as PsiManagerImpl).fileManager as FileManagerImpl
    files.setViewProvider(file.viewProvider.virtualFile, file.viewProvider)
    return file
  }
}