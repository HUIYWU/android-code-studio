package com.tom.rv2ide.language.services.kotlin.backend.analysis.services

import com.tom.rv2ide.language.services.kotlin.backend.analysis.environment.analysisWrite
import com.tom.rv2ide.language.services.kotlin.backend.analysis.scheduler.AnalysisApiGuard
import com.tom.rv2ide.language.services.kotlin.backend.analysis.services.LiveJavaDocumentCommitProcessor.CommitOutcome
import com.tom.rv2ide.progress.ICancelChecker
import java.util.IdentityHashMap
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionStage
import java.util.function.Predicate
import org.jetbrains.kotlin.com.intellij.ide.highlighter.JavaFileType
import org.jetbrains.kotlin.com.intellij.lang.java.JavaLanguage
import org.jetbrains.kotlin.com.intellij.openapi.Disposable
import org.jetbrains.kotlin.com.intellij.openapi.application.ApplicationManager
import org.jetbrains.kotlin.com.intellij.openapi.application.ModalityState
import org.jetbrains.kotlin.com.intellij.openapi.application.TransactionGuard
import org.jetbrains.kotlin.com.intellij.openapi.application.TransactionGuardImpl
import org.jetbrains.kotlin.com.intellij.openapi.command.CommandProcessor
import org.jetbrains.kotlin.com.intellij.openapi.editor.Document
import org.jetbrains.kotlin.com.intellij.openapi.editor.ex.DocumentEx
import org.jetbrains.kotlin.com.intellij.openapi.fileEditor.FileDocumentManager
import org.jetbrains.kotlin.com.intellij.openapi.fileTypes.FileType
import org.jetbrains.kotlin.com.intellij.openapi.project.Project
import org.jetbrains.kotlin.com.intellij.openapi.util.Computable
import org.jetbrains.kotlin.com.intellij.openapi.util.Disposer
import org.jetbrains.kotlin.com.intellij.openapi.util.Key
import org.jetbrains.kotlin.com.intellij.openapi.util.text.StringUtil
import org.jetbrains.kotlin.com.intellij.openapi.vfs.VirtualFile
import org.jetbrains.kotlin.com.intellij.psi.FileViewProvider
import org.jetbrains.kotlin.com.intellij.psi.PsiDocumentManager
import org.jetbrains.kotlin.com.intellij.psi.PsiJavaFile
import org.jetbrains.kotlin.com.intellij.psi.impl.DocumentCommitProcessor
import org.jetbrains.kotlin.com.intellij.psi.impl.PsiDocumentManagerBase
import org.jetbrains.kotlin.com.intellij.testFramework.LightVirtualFile
import org.jetbrains.kotlin.com.intellij.util.Processor
import org.jetbrains.kotlin.com.intellij.util.concurrency.ThreadingAssertions

private val javaDocumentStampInitializedKey = Key.create<Boolean>("acs.live.java.document.stamp.initialized")
private val javaDocumentCreatedKey = Key.create<Boolean>("acs.live.java.document.created")

internal fun <T> onJavaDocumentEdt(action: () -> T): CompletionStage<T> {
  val completion = CompletableFuture<T>()
  val task = Runnable {
    try {
      completion.complete(action())
    } catch (failure: Throwable) {
      completion.completeExceptionally(failure)
    }
  }
  try {
    val application = ApplicationManager.getApplication()
    if (application.isDispatchThread) {
      task.run()
    } else {
      val modality = ModalityState.defaultModalityState()
      val guard = TransactionGuard.getInstance() as TransactionGuardImpl
      application.invokeLater(guard.wrapLaterInvocation(task, modality), modality)
    }
  } catch (failure: Throwable) {
    completion.completeExceptionally(failure)
  }
  return completion
}

internal class LiveJavaFileDocumentManager(
    private val delegate: FileDocumentManager,
) : FileDocumentManager() {
  private class Binding(
      val project: Project,
      val file: PsiJavaFile,
      val virtualFile: VirtualFile,
      val document: DocumentEx,
      val registration: Disposable,
  )

  private val lock = Any()
  private val files = IdentityHashMap<VirtualFile, Binding>()
  private val documents = IdentityHashMap<Document, Binding>()

  private fun initializeJavaDocument(file: VirtualFile, document: DocumentEx) {
    if (ApplicationManager.getApplication().getService(FileDocumentManager::class.java) !== this) return
    if (file !is LightVirtualFile || file.fileType !== JavaFileType.INSTANCE) return
    synchronized(document) {
      if (document.getUserData(javaDocumentStampInitializedKey) != true) {
        document.setModificationStamp(file.modificationStamp)
        document.putUserData(javaDocumentStampInitializedKey, true)
      }
    }
  }

  private fun fireDocumentCreated(
      manager: PsiDocumentManagerBase,
      document: Document,
      file: PsiJavaFile,
  ) {
    check(manager.getCachedViewProviders(document).singleOrNull() === file.viewProvider)
    val shouldFire = synchronized(document) {
      if (document.getUserData(javaDocumentCreatedKey) == true) false
      else {
        document.putUserData(javaDocumentCreatedKey, true)
        true
      }
    }
    if (shouldFire) manager.fireDocumentCreated(document, file)
  }

  private class Registration(manager: LiveJavaFileDocumentManager) : Disposable {
    @Volatile private var manager: LiveJavaFileDocumentManager? = manager
    var binding: Binding? = null
    var session: CommitSession? = null

    override fun dispose() {
      val owner = manager ?: return
      session?.release()
      synchronized(owner.lock) {
        val current = binding ?: return
        owner.files.remove(current.virtualFile)
        owner.documents.remove(current.document)
        binding = null
        session = null
        manager = null
      }
    }
  }

  internal class RevisionSession internal constructor(
      private val commitSession: CommitSession,
      private var revision: Long,
  ) : AutoCloseable {
    private var closed = false

    fun apply(revision: Long, text: CharSequence): CompletionStage<CommitOutcome> {
      ThreadingAssertions.assertEventDispatchThread()
      check(!closed) { "Java revision session is closed" }
      check(revision >= this.revision) { "Java document revision moved backwards" }
      val completion = commitSession.replaceAndObserve(text, requireSameText = revision == this.revision)
      this.revision = revision
      return completion
    }

    override fun close() {
      ThreadingAssertions.assertEventDispatchThread()
      if (!closed) {
        commitSession.closeRevisionSession(this)
        closed = true
      }
    }
  }

  internal class CommitSession internal constructor(
      project: Project,
      document: DocumentEx,
      registration: Disposable,
      manager: PsiDocumentManagerBase,
      processor: LiveJavaDocumentCommitProcessor,
  ) : AutoCloseable {
    private class State(
        val project: Project,
        val document: DocumentEx,
        val registration: Disposable,
        val manager: PsiDocumentManagerBase,
        val processor: LiveJavaDocumentCommitProcessor,
    )

    private var state: State? = State(project, document, registration, manager, processor)
    private var revisionSession: RevisionSession? = null
    private var closing = false

    internal fun openRevisionSession(initialRevision: Long): RevisionSession {
      check(initialRevision >= 0L) { "Java document revision must not be negative" }
      synchronized(this) {
        check(state != null) { "Java commit session is closed" }
        check(revisionSession == null) { "Java revision session is already open" }
        return RevisionSession(this@CommitSession, initialRevision).also {
          revisionSession = it
        }
      }
    }

    internal fun replaceAndObserve(
        text: CharSequence,
        requireSameText: Boolean,
    ): CompletionStage<CommitOutcome> {
      ThreadingAssertions.assertEventDispatchThread()
      val current = synchronized(this) { checkNotNull(state) { "Java commit session is closed" } }
      AnalysisApiGuard.withAccess(ICancelChecker.NOOP) {
        ApplicationManager.getApplication().runWriteAction {
          current.project.analysisWrite {
            check(!current.project.isDisposed)
            check(!closing) { "Java commit session is closing" }
            val document = current.document
            check(!document.isInEventsHandling && !document.isInBulkUpdate)
            check(!current.manager.isCommitInProgress)
            val sameText = StringUtil.equals(document.immutableCharSequence, text)
            check(!requireSameText || sameText) { "Java revision reused with different text" }
            if (!sameText) {
              CommandProcessor.getInstance().runUndoTransparentAction {
                document.replaceString(0, document.textLength, text)
              }
            }
            check(StringUtil.equals(document.immutableCharSequence, text))
          }
        }
      }
      return try {
        current.processor.observeCommit(current.project, current.document)
      } catch (failure: Throwable) {
        CompletableFuture<CommitOutcome>().also { it.completeExceptionally(failure) }
      }
    }

    internal fun closeRevisionSession(session: RevisionSession) {
      synchronized(this) {
        check(revisionSession === session) { "Java revision session is not active" }
        revisionSession = null
      }
    }

    init {
      document.addDocumentListener(manager, registration)
      document.addDocumentListener(manager.PriorityEventCollector(), registration)
    }

    override fun close() {
      ThreadingAssertions.assertEventDispatchThread()
      val current = synchronized(this) { state } ?: return
      check(!closing) { "Java commit session is already closing" }
      check(synchronized(this) { revisionSession == null }) { "Java revision session is still open" }
      closing = true
      try {
        AnalysisApiGuard.withAccess(ICancelChecker.NOOP) {
          ApplicationManager.getApplication().runWriteAction {
            current.project.analysisWrite {
              val document = current.document
              check(!current.project.isDisposed)
              check(!document.isInEventsHandling && !document.isInBulkUpdate)
              check(!current.manager.isCommitInProgress)
              current.manager.commitDocument(document)
              check(current.manager.isCommitted(document))
              check(current.manager.getEventsSinceCommit(document).isEmpty())
              Disposer.dispose(current.registration)
            }
          }
        }
      } finally {
        closing = false
      }
    }

    internal fun discard() {
      val registration = synchronized(this) { state?.registration } ?: return
      Disposer.dispose(registration)
    }

    internal fun release() {
      val current = synchronized(this) {
        state.also { state = null }
      } ?: return
      current.processor.cancelPending(current.document)
    }
  }

  fun openCommitSession(file: PsiJavaFile): CommitSession {
    ThreadingAssertions.assertEventDispatchThread()
    val application = ApplicationManager.getApplication()
    check(application.getService(FileDocumentManager::class.java) === this)
    val processor = application.getService(DocumentCommitProcessor::class.java) as LiveJavaDocumentCommitProcessor
    val project = file.project
    return AnalysisApiGuard.withAccess(ICancelChecker.NOOP) {
      application.runWriteAction(Computable {
        project.analysisWrite {
          check(!project.isDisposed)
          synchronized(lock) {
            files[file.viewProvider.virtualFile]?.let { existing ->
              check(existing.file === file)
              return@analysisWrite checkNotNull((existing.registration as Registration).session) {
                "Java Document already has an association-only registration"
              }
            }
          }
          val manager = PsiDocumentManager.getInstance(project) as PsiDocumentManagerBase
          val registration = register(file) as Registration
          try {
            val binding = checkNotNull(registration.binding)
            check(manager.isCommitted(binding.document))
            check(manager.getEventsSinceCommit(binding.document).isEmpty())
            check(manager.getCachedViewProviders(binding.document).singleOrNull() === file.viewProvider)
            initializeJavaDocument(binding.virtualFile, binding.document)
            CommitSession(project, binding.document, registration, manager, processor).also {
              registration.session = it
              fireDocumentCreated(manager, binding.document, file)
            }
          } catch (failure: Throwable) {
            Disposer.dispose(registration)
            throw failure
          }
        }
      })
    }
  }

  fun register(file: PsiJavaFile): Disposable {
    ThreadingAssertions.assertEventDispatchThread()
    val project = file.project
    check(!project.isDisposed)
    require(file.isValid)
    val provider = file.viewProvider
    val virtualFile = provider.virtualFile
    require(virtualFile is LightVirtualFile)
    require(virtualFile.isValid)
    require(provider.isEventSystemEnabled)
    require(provider.baseLanguage === JavaLanguage.INSTANCE)
    require(provider.allFiles.singleOrNull() === file)

    synchronized(lock) {
      files[virtualFile]?.let {
        check(it.file === file) { "Java virtual file is already managed by another PSI file" }
        return it.registration
      }
    }

    val document = requireNotNull(delegate.getDocument(virtualFile)) as DocumentEx
    check(!document.isInEventsHandling && !document.isInBulkUpdate)
    check(delegate.getFile(document) === virtualFile)
    check(StringUtil.equals(document.immutableCharSequence, file.text)) {
      "Java Document and PSI must agree before registration"
    }
    val registration = Registration(this)
    val binding = Binding(project, file, virtualFile, document, registration)
    synchronized(lock) {
      check(!files.containsKey(virtualFile))
      check(!documents.containsKey(document))
      registration.binding = binding
      files[virtualFile] = binding
      documents[document] = binding
    }
    if (!Disposer.tryRegister(project, registration)) {
      Disposer.dispose(registration)
      error("Java project was disposed during Document registration")
    }
    return registration
  }

  fun getManagedFile(project: Project, document: Document): PsiJavaFile? = synchronized(lock) {
    documents[document]?.takeIf { it.project === project }?.file
  }

  override fun getDocument(file: VirtualFile): Document? =
      synchronized(lock) { files[file]?.document } ?: delegate.getDocument(file)

  override fun getDocument(file: VirtualFile, preferredProject: Project): Document? =
      synchronized(lock) { files[file]?.document } ?: delegate.getDocument(file, preferredProject)

  override fun getCachedDocument(file: VirtualFile): Document? =
      synchronized(lock) { files[file]?.document } ?: delegate.getCachedDocument(file)

  override fun getFile(document: Document): VirtualFile? =
      synchronized(lock) { documents[document]?.virtualFile } ?: delegate.getFile(document)

  override fun saveAllDocuments() = delegate.saveAllDocuments()

  override fun saveDocuments(filter: Predicate<in Document>) = delegate.saveDocuments(filter)

  override fun saveDocument(document: Document) = delegate.saveDocument(document)

  override fun saveDocumentAsIs(document: Document) = delegate.saveDocumentAsIs(document)

  override fun getUnsavedDocuments(): Array<Document> = delegate.unsavedDocuments

  override fun processUnsavedDocuments(processor: Processor<in Document>): Boolean =
      delegate.processUnsavedDocuments(processor)

  override fun isDocumentUnsaved(document: Document): Boolean = delegate.isDocumentUnsaved(document)

  override fun isFileModified(file: VirtualFile): Boolean = delegate.isFileModified(file)

  override fun isPartialPreviewOfALargeFile(document: Document): Boolean =
      delegate.isPartialPreviewOfALargeFile(document)

  override fun reloadFromDisk(document: Document) = delegate.reloadFromDisk(document)

  override fun reloadFromDisk(document: Document, project: Project?) = delegate.reloadFromDisk(document, project)

  override fun reloadFiles(vararg files: VirtualFile) = delegate.reloadFiles(*files)

  override fun reloadBinaryFiles() = delegate.reloadBinaryFiles()

  override fun reloadFileTypes(fileTypes: Set<FileType>) = delegate.reloadFileTypes(fileTypes)

  override fun getLineSeparator(file: VirtualFile?, project: Project?): String = delegate.getLineSeparator(file, project)

  override fun requestWriting(document: Document, project: Project?): Boolean = delegate.requestWriting(document, project)

  override fun requestWritingStatus(document: Document, project: Project?): FileDocumentManager.WriteAccessStatus =
      delegate.requestWritingStatus(document, project)

  override fun findCachedPsiInAnyProject(file: VirtualFile): FileViewProvider? = delegate.findCachedPsiInAnyProject(file)
}
