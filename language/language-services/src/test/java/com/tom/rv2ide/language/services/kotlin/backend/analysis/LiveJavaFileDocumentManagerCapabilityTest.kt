package com.tom.rv2ide.language.services.kotlin.backend.analysis

import com.tom.rv2ide.app.BaseApplication
import com.tom.rv2ide.language.services.kotlin.backend.analysis.environment.KotlinProjectEnvironmentBootstrap
import com.tom.rv2ide.language.services.kotlin.backend.analysis.environment.installAnalysisProjectLock
import com.tom.rv2ide.language.services.kotlin.backend.analysis.services.LiveJavaFileDocumentManager
import org.jetbrains.kotlin.K1Deprecation
import org.jetbrains.kotlin.cli.common.CLIConfigurationKeys
import org.jetbrains.kotlin.cli.jvm.compiler.KotlinCoreProjectEnvironment
import org.jetbrains.kotlin.com.intellij.ide.highlighter.JavaFileType
import org.jetbrains.kotlin.com.intellij.mock.MockFileDocumentManagerImpl
import org.jetbrains.kotlin.com.intellij.openapi.Disposable
import org.jetbrains.kotlin.com.intellij.openapi.editor.Document
import org.jetbrains.kotlin.com.intellij.openapi.editor.impl.DocumentImpl
import org.jetbrains.kotlin.com.intellij.openapi.fileEditor.FileDocumentManager
import org.jetbrains.kotlin.com.intellij.openapi.project.Project
import org.jetbrains.kotlin.com.intellij.openapi.util.Disposer
import org.jetbrains.kotlin.com.intellij.openapi.vfs.VirtualFile
import org.jetbrains.kotlin.com.intellij.psi.PsiDocumentListener
import org.jetbrains.kotlin.com.intellij.psi.PsiFile
import org.jetbrains.kotlin.com.intellij.psi.PsiFileFactory
import org.jetbrains.kotlin.com.intellij.psi.PsiJavaFile
import org.jetbrains.kotlin.com.intellij.psi.PsiManager
import org.jetbrains.kotlin.com.intellij.psi.impl.PsiManagerImpl
import org.jetbrains.kotlin.com.intellij.psi.impl.file.impl.FileManagerImpl
import org.jetbrains.kotlin.com.intellij.testFramework.LightVirtualFile
import org.jetbrains.kotlin.config.CompilerConfiguration
import org.jetbrains.kotlin.idea.KotlinFileType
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

@OptIn(K1Deprecation::class)
@RunWith(RobolectricTestRunner::class)
@Config(application = BaseApplication::class)
class LiveJavaFileDocumentManagerCapabilityTest {
  @Test
  fun adoptsExistingDocumentAndDeduplicatesRegistration() {
    KotlinAnalysisTestSupport.prepareAnalysisPaths()
    val owner = Disposer.newDisposable("java-document-adoption")
    try {
      val environment = createEnvironment(owner)
      assertTrue(environment.environment.application.isDispatchThread)
      val delegate = FileDocumentManager.getInstance()
      val manager = LiveJavaFileDocumentManager(delegate)
      val file = createFile(environment.project)
      val virtualFile = file.viewProvider.virtualFile
      val document = requireNotNull(delegate.getDocument(virtualFile))
      val stamp = document.modificationStamp
      val registration = manager.register(file)

      assertSame(delegate, FileDocumentManager.getInstance())
      assertSame(document, manager.getDocument(virtualFile))
      assertSame(document, manager.getDocument(virtualFile, environment.project))
      assertSame(document, manager.getCachedDocument(virtualFile))
      assertSame(virtualFile, manager.getFile(document))
      assertSame(file, manager.getManagedFile(environment.project, document))
      assertEquals(stamp, document.modificationStamp)
      assertSame(registration, manager.register(file))

      Disposer.dispose(registration)
      assertNull(manager.getManagedFile(environment.project, document))
      assertSame(delegate.getCachedDocument(virtualFile), manager.getCachedDocument(virtualFile))
      assertSame(document, manager.getDocument(virtualFile))
      val next = manager.register(file)
      assertNotSame(registration, next)
      assertSame(document, manager.getCachedDocument(virtualFile))
      Disposer.dispose(next)
      assertNull(manager.getManagedFile(environment.project, document))
    } finally {
      Disposer.dispose(owner)
    }
  }

  @Test
  fun initializesJavaOverlayStampAndFiresDocumentCreatedOnce() {
    KotlinAnalysisTestSupport.prepareAnalysisPaths()
    val owner = Disposer.newDisposable("java-document-created")
    try {
      val environment = createEnvironment(owner)
      val application = environment.environment.application
      val documents = requireNotNull(application.getService(FileDocumentManager::class.java)) as LiveJavaFileDocumentManager
      val project = environment.project
      val stamp = 123456789L
      val file = createFile(project, stamp = stamp)
      val virtualFile = file.viewProvider.virtualFile
      val delegateDocument = requireNotNull(FileDocumentManager.getInstance().getDocument(virtualFile))
      assertFalse(stamp == delegateDocument.modificationStamp)
      val association = documents.register(file)
      assertFalse(stamp == delegateDocument.modificationStamp)
      Disposer.dispose(association)

      var created = 0
      val connection = project.messageBus.connect(owner)
      connection.subscribe(PsiDocumentListener.TOPIC, object : PsiDocumentListener {
        override fun documentCreated(createdDocument: Document, psiFile: PsiFile?, eventProject: Project) {
          assertSame(project, eventProject)
          assertSame(file, psiFile)
          assertSame(delegateDocument, createdDocument)
          assertEquals(stamp, createdDocument.modificationStamp)
          created++
        }
      })

      val session = documents.openCommitSession(file)
      assertSame(session, documents.openCommitSession(file))
      assertEquals(1, created)
      assertEquals(stamp, delegateDocument.modificationStamp)
      session.close()

      val reopened = documents.openCommitSession(file)
      assertEquals(1, created)
      assertEquals(stamp, delegateDocument.modificationStamp)
      reopened.close()
    } finally {
      Disposer.dispose(owner)
    }
  }

  @Test
  fun leavesUnregisteredJavaAndKotlinRequestsOnDelegate() {
    KotlinAnalysisTestSupport.prepareAnalysisPaths()
    val owner = Disposer.newDisposable("java-document-delegation")
    try {
      val environment = createEnvironment(owner)
      val delegate = CountingDelegate()
      val manager = LiveJavaFileDocumentManager(delegate)
      val javaFile = createFile(environment.project).viewProvider.virtualFile
      val kotlinFile = LightVirtualFile("Untaken.kt", KotlinFileType.INSTANCE, "class Untaken")
      val javaDocument = requireNotNull(manager.getDocument(javaFile))
      val kotlinDocument = requireNotNull(manager.getDocument(kotlinFile))

      assertEquals(2, delegate.documentRequests)
      assertNull(manager.getCachedDocument(javaFile))
      assertNull(manager.getCachedDocument(kotlinFile))
      assertEquals(2, delegate.cachedRequests)
      assertSame(javaFile, manager.getFile(javaDocument))
      assertSame(kotlinFile, manager.getFile(kotlinDocument))
      assertNull(manager.getManagedFile(environment.project, javaDocument))
      assertNull(manager.getManagedFile(environment.project, kotlinDocument))
      assertEquals("class Untaken", kotlinDocument.text)
    } finally {
      Disposer.dispose(owner)
    }
  }

  @Test
  fun projectDisposalReleasesOnlyItsOwnBindings() {
    KotlinAnalysisTestSupport.prepareAnalysisPaths()
    val owner = Disposer.newDisposable("java-document-projects")
    try {
      val firstOwner = Disposer.newDisposable("java-document-first")
      val secondOwner = Disposer.newDisposable("java-document-second")
      Disposer.register(owner, firstOwner)
      Disposer.register(owner, secondOwner)
      val first = createEnvironment(firstOwner)
      val second = createEnvironment(secondOwner)
      val delegate = FileDocumentManager.getInstance()
      val manager = LiveJavaFileDocumentManager(delegate)
      val firstFile = createFile(first.project)
      val secondFile = createFile(second.project)
      val firstVirtualFile = firstFile.viewProvider.virtualFile
      val secondVirtualFile = secondFile.viewProvider.virtualFile
      val firstRegistration = manager.register(firstFile)
      val secondRegistration = manager.register(secondFile)
      val firstDocument = requireNotNull(manager.getCachedDocument(firstVirtualFile))
      val secondDocument = requireNotNull(manager.getCachedDocument(secondVirtualFile))

      assertNotSame(firstDocument, secondDocument)
      assertNull(manager.getManagedFile(second.project, firstDocument))
      Disposer.dispose(firstOwner)
      assertTrue(Disposer.isDisposed(firstRegistration))
      assertNull(manager.getManagedFile(first.project, firstDocument))
      assertSame(delegate.getCachedDocument(firstVirtualFile), manager.getCachedDocument(firstVirtualFile))
      assertFalse(Disposer.isDisposed(secondRegistration))
      assertSame(secondFile, manager.getManagedFile(second.project, secondDocument))
      assertSame(secondDocument, manager.getCachedDocument(secondVirtualFile))

      Disposer.dispose(secondOwner)
      assertTrue(Disposer.isDisposed(secondRegistration))
      assertNull(manager.getManagedFile(second.project, secondDocument))
    } finally {
      Disposer.dispose(owner)
    }
  }

  @Test
  fun rejectsNonEventPsiAndSharedVirtualFileAcrossProjects() {
    KotlinAnalysisTestSupport.prepareAnalysisPaths()
    val owner = Disposer.newDisposable("java-document-boundary")
    try {
      val first = createEnvironment(owner)
      val second = createEnvironment(owner)
      val delegate = CountingDelegate()
      val manager = LiveJavaFileDocumentManager(delegate)
      val nonEventFile = createFile(first.project, eventSystemEnabled = false)
      assertFalse(nonEventFile.viewProvider.isEventSystemEnabled)
      assertTrue(runCatching { manager.register(nonEventFile) }.exceptionOrNull() is IllegalArgumentException)
      assertEquals(0, delegate.documentRequests)

      val firstFile = createFile(first.project)
      val registration = manager.register(firstFile)
      val virtualFile = firstFile.viewProvider.virtualFile
      val document = requireNotNull(manager.getCachedDocument(virtualFile))
      val otherFile = requireNotNull(PsiManager.getInstance(second.project).findFile(virtualFile)) as PsiJavaFile
      assertTrue(runCatching { manager.register(otherFile) }.exceptionOrNull() is IllegalStateException)
      assertEquals(1, delegate.documentRequests)
      assertSame(registration, manager.register(firstFile))
      assertSame(firstFile, manager.getManagedFile(first.project, document))
      assertNull(manager.getManagedFile(second.project, document))
    } finally {
      Disposer.dispose(owner)
    }
  }

  private fun createEnvironment(owner: Disposable): KotlinCoreProjectEnvironment {
    val configuration = CompilerConfiguration().apply {
      put(CLIConfigurationKeys.INTELLIJ_PLUGIN_ROOT, KotlinAnalysisTestSupport.analysisApiJar())
    }
    return KotlinProjectEnvironmentBootstrap.createProjectEnvironment(owner, configuration).also {
      it.project.installAnalysisProjectLock()
    }
  }

  private fun createFile(
      project: Project,
      eventSystemEnabled: Boolean = true,
      stamp: Long = 0L,
  ): PsiJavaFile {
    val file = PsiFileFactory.getInstance(project).createFileFromText(
        "ManagedDocumentProbe.java", JavaFileType.INSTANCE,
        "class ManagedDocumentProbe { int value = 1; }", stamp, eventSystemEnabled, false,
    ) as PsiJavaFile
    val files = (PsiManager.getInstance(project) as PsiManagerImpl).fileManager as FileManagerImpl
    files.setViewProvider(file.viewProvider.virtualFile, file.viewProvider)
    return file
  }

  private class CountingDelegate : MockFileDocumentManagerImpl(null, { DocumentImpl(it) }) {
    var documentRequests = 0
    var cachedRequests = 0

    override fun getDocument(file: VirtualFile): Document? {
      documentRequests++
      return super.getDocument(file)
    }

    override fun getCachedDocument(file: VirtualFile): Document? {
      cachedRequests++
      return super.getCachedDocument(file)
    }
  }
}
