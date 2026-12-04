package com.tom.rv2ide.language.services.kotlin.backend.analysis.services

import com.tom.rv2ide.common.logging.IdeLogConfig
import com.tom.rv2ide.language.services.kotlin.logging.KlsLogs
import com.tom.rv2ide.language.services.kotlin.backend.analysis.environment.analysisMutation
import com.tom.rv2ide.language.services.kotlin.backend.analysis.environment.analysisRead
import com.tom.rv2ide.language.services.kotlin.backend.analysis.environment.analysisWrite
import com.tom.rv2ide.language.services.kotlin.backend.analysis.environment.invalidateAnalysis
import com.tom.rv2ide.language.services.kotlin.backend.analysis.live.liveBackingPath
import com.tom.rv2ide.language.services.kotlin.backend.analysis.scheduler.AnalysisApiGuard
import com.tom.rv2ide.progress.ICancelChecker
import java.util.IdentityHashMap
import java.util.concurrent.CancellationException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionStage
import java.util.concurrent.Future
import org.jetbrains.kotlin.com.intellij.lang.FileASTNode
import org.jetbrains.kotlin.com.intellij.openapi.Disposable
import org.jetbrains.kotlin.com.intellij.openapi.application.ApplicationManager
import org.jetbrains.kotlin.com.intellij.openapi.application.ModalityState
import org.jetbrains.kotlin.com.intellij.openapi.application.TransactionGuard
import org.jetbrains.kotlin.com.intellij.openapi.application.TransactionGuardImpl
import org.jetbrains.kotlin.com.intellij.openapi.editor.Document
import org.jetbrains.kotlin.com.intellij.openapi.editor.ex.DocumentEx
import org.jetbrains.kotlin.com.intellij.openapi.fileEditor.FileDocumentManager
import org.jetbrains.kotlin.com.intellij.openapi.progress.EmptyProgressIndicator
import org.jetbrains.kotlin.com.intellij.openapi.progress.ProgressIndicatorProvider
import org.jetbrains.kotlin.com.intellij.openapi.progress.ProcessCanceledException
import org.jetbrains.kotlin.com.intellij.openapi.progress.ProgressManager
import org.jetbrains.kotlin.com.intellij.openapi.progress.util.ProgressIndicatorBase
import org.jetbrains.kotlin.com.intellij.openapi.project.Project
import org.jetbrains.kotlin.com.intellij.openapi.util.Computable
import org.jetbrains.kotlin.com.intellij.openapi.util.Disposer
import org.jetbrains.kotlin.com.intellij.openapi.util.text.StringUtil
import org.jetbrains.kotlin.com.intellij.psi.FileViewProvider
import org.jetbrains.kotlin.com.intellij.psi.PsiDocumentManager
import org.jetbrains.kotlin.com.intellij.psi.PsiFile
import org.jetbrains.kotlin.com.intellij.psi.PsiJavaFile
import org.jetbrains.kotlin.com.intellij.psi.util.PsiModificationTracker
import org.jetbrains.kotlin.com.intellij.psi.impl.BlockSupportImpl
import org.jetbrains.kotlin.com.intellij.psi.impl.BooleanRunnable
import org.jetbrains.kotlin.com.intellij.psi.impl.LiveDocumentCommitAccess
import org.jetbrains.kotlin.com.intellij.psi.impl.PsiDocumentManagerBase
import org.jetbrains.kotlin.com.intellij.psi.text.BlockSupport
import org.jetbrains.kotlin.com.intellij.util.concurrency.ThreadingAssertions

internal class LiveJavaDocumentCommitProcessor(
    private val documents: LiveJavaFileDocumentManager,
    private val executeBackground: (Runnable) -> Future<*> = {
      ApplicationManager.getApplication().executeOnPooledThread(it)
    },
) : org.jetbrains.kotlin.com.intellij.psi.impl.DocumentCommitProcessor, Disposable {
  internal enum class CommitOutcome { COMMITTED, SUPERSEDED }

  private class Observation(
      val sequence: Int,
  ) {
    val result = CompletableFuture<CommitOutcome>()
  }

  private class Request(
      val project: Project,
      val file: PsiJavaFile,
      val document: DocumentEx,
      val reason: Any,
      val modality: ModalityState,
  )

  private class PreparedCommit(
      val project: Project,
      val file: PsiJavaFile,
      val document: DocumentEx,
      val provider: FileViewProvider,
      val sequence: Int,
      val oldNode: FileASTNode,
      val newText: CharSequence,
      val result: BlockSupportImpl.ReparseResult?,
      val injected: List<BooleanRunnable>,
      val noIncrementalReparse: Boolean?,
  )

  private class Pending(owner: LiveJavaDocumentCommitProcessor, request: Request) : Runnable, Disposable {
    @Volatile var owner: LiveJavaDocumentCommitProcessor? = owner
    var request: Request? = request
    var started = false
    var ready = false
    var preparing = false
    val observations = ArrayList<Observation>(1)
    var future: Future<*>? = null
    var prepared: PreparedCommit? = null
    var failure: Throwable? = null
    val stopped = CompletableFuture<Unit>()
    val indicator = ProgressIndicatorBase()
    @Volatile var abandoned = false
    val cancellation = object : ICancelChecker.Default() {
      override fun isCancelled(): Boolean = indicator.isCanceled || abandoned
    }

    override fun run() {
      owner?.runPending(this)
    }

    override fun dispose() {
      val processor = owner ?: return
      val submitted: Future<*>?
      val observers: List<Observation>
      val finished: Boolean
      synchronized(processor.lock) {
        val current = request ?: return
        abandoned = true
        if (processor.pending[current.document] === this) processor.pending.remove(current.document)
        request = null
        prepared = null
        failure = null
        owner = null
        finished = !preparing
        submitted = future
        future = null
        observers = observations.toList()
        observations.clear()
      }
      indicator.cancel()
      submitted?.cancel(false)
      if (finished) stopped.complete(Unit)
      if (observers.isNotEmpty()) {
        stopped.thenRun {
          val cancelled = CancellationException("Java commit was cancelled or disposed")
          observers.forEach { it.result.completeExceptionally(cancelled) }
        }
      }
    }
  }

  private val lock = Any()
  private val pending = IdentityHashMap<Document, Pending>()
  @Volatile private var disposed = false

  override fun commitSynchronously(document: Document, project: Project, psiFile: PsiFile) {
    ThreadingAssertions.assertEventDispatchThread()
    check(!disposed)
    var queued: Pending? = null
    var observers: List<Observation> = emptyList()
    var sequence = 0
    try {
      AnalysisApiGuard.withAccess(ICancelChecker.NOOP) {
        ApplicationManager.getApplication().runWriteAction {
          project.analysisWrite {
            check(!disposed && !project.isDisposed)
            check(FileDocumentManager.getInstance() === documents)
            val file = checkNotNull(documents.getManagedFile(project, document)) {
              "Document is not registered for Java commit"
            }
            check(file === psiFile)
            queued = synchronized(lock) { pending[document] }
            observers = queued?.let(::takeObservations).orEmpty()
            sequence = (document as DocumentEx).modificationSequence
            queued?.let(Disposer::dispose)
            commitNow(document, project, file)
          }
        }
      }
    } catch (failure: Throwable) {
      finishObservations(queued, observers, sequence, failure)
      throw failure
    }
    finishObservations(queued, observers, sequence, null)
  }

  internal fun observeCommit(
      project: Project,
      document: Document,
  ): CompletionStage<CommitOutcome> {
    ThreadingAssertions.assertEventDispatchThread()
    val manager = PsiDocumentManager.getInstance(project) as PsiDocumentManagerBase
    val file = checkNotNull(documents.getManagedFile(project, document))
    check(!disposed && !project.isDisposed)
    val observation = Observation((document as DocumentEx).modificationSequence)
    if (manager.isCommitted(document)) {
      observation.result.complete(CommitOutcome.COMMITTED)
      return observation.result
    }
    synchronized(lock) {
      pending[document]?.let {
        check(it.request?.file === file)
        it.observations.add(observation)
        return observation.result.thenApply { it }
      }
    }
    commitAsynchronously(
        project, manager, document, "Observed Java commit", ModalityState.defaultModalityState(),
        manager.getCachedViewProviders(document),
    )
    synchronized(lock) {
      val task = checkNotNull(pending[document]) { "Java commit was not scheduled" }
      task.observations.add(observation)
    }
    return observation.result.thenApply { it }
  }

  override fun commitAsynchronously(
      project: Project,
      documentManager: PsiDocumentManagerBase,
      document: Document,
      reason: Any,
      modality: ModalityState,
      cachedViewProviders: List<FileViewProvider>,
  ) {
    ThreadingAssertions.assertEventDispatchThread()
    check(!disposed && !project.isDisposed)
    check(documentManager === PsiDocumentManager.getInstance(project))
    val file = checkNotNull(documents.getManagedFile(project, document)) {
      "Document is not registered for Java commit"
    }
    check(cachedViewProviders.singleOrNull() === file.viewProvider)
    val transactionGuard = TransactionGuard.getInstance() as TransactionGuardImpl
    transactionGuard.assertWriteSafeContext(modality)
    val task = synchronized(lock) {
      check(!disposed)
      pending[document]?.let {
        check(it.request?.file === file)
        return
      }
      Pending(this, Request(project, file, document as DocumentEx, reason, modality)).also { pending[document] = it }
    }
    try {
      if (!Disposer.tryRegister(project, task)) {
        Disposer.dispose(task)
        return
      }
      postPending(task)
    } catch (failure: Throwable) {
      Disposer.dispose(task)
      throw failure
    }
  }

  internal fun cancelPending(document: Document) {
    val task = synchronized(lock) { pending[document] }
    task?.let(Disposer::dispose)
  }

  private fun takeObservations(task: Pending): List<Observation> = synchronized(lock) {
    task.observations.toList().also { task.observations.clear() }
  }

  private fun finishObservations(
      task: Pending?,
      observers: List<Observation>,
      sequence: Int,
      failure: Throwable?,
  ) {
    if (observers.isEmpty()) return
    val stopped = checkNotNull(task).stopped
    stopped.thenRun {
      observers.forEach { observation ->
        if (failure != null) observation.result.completeExceptionally(failure)
        else observation.result.complete(
            if (observation.sequence == sequence) CommitOutcome.COMMITTED else CommitOutcome.SUPERSEDED,
        )
      }
    }
  }

  private fun postPending(task: Pending) {
    val modality = synchronized(lock) { task.request?.modality } ?: return
    val transactionGuard = TransactionGuard.getInstance() as TransactionGuardImpl
    ApplicationManager.getApplication().invokeLater(transactionGuard.wrapLaterInvocation(task, modality), modality)
  }

  private fun runPending(task: Pending) {
    ThreadingAssertions.assertEventDispatchThread()
    val ready = synchronized(lock) {
      if (task.owner !== this) return
      if (!task.ready && task.started) return
      task.started = true
      task.ready
    }
    if (ready) {
      completePending(task)
      return
    }
    val future = try {
      executeBackground(Runnable { task.owner?.preparePending(task) })
    } catch (failure: Throwable) {
      val observers = takeObservations(task)
      Disposer.dispose(task)
      if (observers.isEmpty()) throw failure
      finishObservations(task, observers, 0, failure)
      return
    }
    synchronized(lock) {
      if (task.owner === this) task.future = future else future.cancel(false)
    }
  }

  private fun preparePending(task: Pending) {
    val request = synchronized(lock) {
      val current = task.request ?: return
      task.preparing = true
      current
    }
    try {
      preparePending(task, request)
    } catch (failure: Throwable) {
      val observers = takeObservations(task)
      Disposer.dispose(task)
      if (observers.isEmpty()) throw failure
      finishObservations(task, observers, 0, failure)
    } finally {
      synchronized(lock) { task.preparing = false }
      task.stopped.complete(Unit)
    }
  }

  private fun preparePending(task: Pending, request: Request) {
    var prepared: PreparedCommit? = null
    var failure: Throwable? = null
    try {
      check(!ApplicationManager.getApplication().isDispatchThread())
      ProgressManager.getInstance().runProcess(Runnable {
        prepared = AnalysisApiGuard.withAccess(task.cancellation) {
          if (disposed || request.project.isDisposed) return@withAccess null
          ApplicationManager.getApplication().runReadAction(Computable {
            request.project.analysisRead {
              task.indicator.checkCanceled()
              if (!canPrepare(request)) return@analysisRead null
              prepareCommit(request.document, request.project, request.file)
            }
          })
        }
      }, task.indicator)
    } catch (cancelled: ProcessCanceledException) {
      if (!task.indicator.isCanceled) failure = cancelled
    } catch (cancelled: java.util.concurrent.CancellationException) {
      if (!task.indicator.isCanceled) failure = cancelled
    } catch (error: Throwable) {
      failure = error
    }
    synchronized(lock) {
      if (task.owner !== this) return
      task.prepared = prepared
      task.failure = failure
      task.ready = true
    }
    postPending(task)
  }

  private fun canPrepare(request: Request): Boolean {
    if (disposed || request.project.isDisposed) return false
    if (documents.getManagedFile(request.project, request.document) !== request.file) return false
    if (!request.file.isValid) return false
    if (request.document.isInBulkUpdate || request.document.isInEventsHandling) return false
    val manager = PsiDocumentManager.getInstance(request.project) as PsiDocumentManagerBase
    return !manager.isCommitted(request.document) && !manager.isCommitInProgress
  }

  private fun completePending(task: Pending) {
    val request: Request
    val prepared: PreparedCommit?
    val failure: Throwable?
    synchronized(lock) {
      request = task.request ?: return
      prepared = task.prepared
      failure = task.failure
    }
    var superseded = false
    var observers: List<Observation> = emptyList()
    var committedSequence: Int? = null
    try {
      AnalysisApiGuard.withAccess(ICancelChecker.NOOP) {
        if (synchronized(lock) { task.owner !== this } || disposed || request.project.isDisposed) return@withAccess
        failure?.let { throw it }
        ApplicationManager.getApplication().runWriteAction {
          request.project.analysisWrite {
            if (!canPrepare(request)) return@analysisWrite
            val manager = PsiDocumentManager.getInstance(request.project) as PsiDocumentManagerBase
            if (prepared == null || request.document.modificationSequence != prepared.sequence) {
              superseded = true
              return@analysisWrite
            }
            if (request.file.viewProvider !== prepared.provider ||
                manager.getCachedViewProviders(request.document).singleOrNull() !== prepared.provider) return@analysisWrite
            observers = takeObservations(task)
            Disposer.dispose(task)
            finishPrepared(prepared, false, request.reason)
            committedSequence = prepared.sequence
          }
        }
      }
    } catch (error: Throwable) {
      if (observers.isEmpty()) observers = takeObservations(task)
      Disposer.dispose(task)
      if (observers.isEmpty()) throw error
      finishObservations(task, observers, 0, error)
      return
    } finally {
      if (superseded) observers = takeObservations(task)
      Disposer.dispose(task)
    }
    committedSequence?.let { finishObservations(task, observers, it, null) }
    if (superseded) {
      try {
        val manager = PsiDocumentManager.getInstance(request.project) as PsiDocumentManagerBase
        commitAsynchronously(
            request.project, manager, request.document, request.reason, request.modality,
            manager.getCachedViewProviders(request.document),
        )
        synchronized(lock) {
          checkNotNull(pending[request.document]) { "Superseded Java commit was not rescheduled" }
              .observations.addAll(observers)
        }
      } catch (error: Throwable) {
        if (observers.isEmpty()) throw error
        finishObservations(task, observers, 0, error)
      }
    }
  }

  private fun commitNow(document: DocumentEx, project: Project, file: PsiJavaFile) {
    finishPrepared(prepareCommit(document, project, file), true, "Live Java synchronous commit")
  }

  private fun prepareCommit(document: DocumentEx, project: Project, file: PsiJavaFile): PreparedCommit {
    val manager = PsiDocumentManager.getInstance(project) as PsiDocumentManagerBase
    check(!document.isInEventsHandling && !document.isInBulkUpdate)
    check(file.isValid)
    val provider = file.viewProvider
    check(provider.isEventSystemEnabled && provider.allFiles.singleOrNull() === file)
    check(manager.getCachedViewProviders(document).singleOrNull() === provider)
    check(!manager.isCommitted(document))
    val sequence = document.modificationSequence
    val oldText = manager.getLastCommittedText(document)
    val newText = document.immutableCharSequence
    val indicator = ProgressIndicatorProvider.getGlobalProgressIndicator() ?: EmptyProgressIndicator()
    indicator.checkCanceled()
    val oldNode = checkNotNull(file.node)
    check(StringUtil.equals(oldNode.chars, oldText)) { "PSI does not match the last committed Document" }
    check(manager.getEventsSinceCommit(document).isNotEmpty()) { "Missing Java Document change events" }
    val range = LiveDocumentCommitAccess.getChangedPsiRange(file, document, oldText, newText)
    val noIncrementalReparse = document.getUserData(BlockSupport.DO_NOT_REPARSE_INCREMENTALLY)
    var injected: List<BooleanRunnable> = emptyList()
    val result = if (range == null) {
      check(StringUtil.equals(oldText, newText)) { "Document changes have no matching PSI range" }
      null
    } else {
      if (noIncrementalReparse != null) file.putUserData(BlockSupport.DO_NOT_REPARSE_INCREMENTALLY, noIncrementalReparse)
      try {
        BlockSupportImpl.reparse(file, oldNode, range, newText, indicator, oldText).also {
          injected = LiveDocumentCommitAccess.reparseChangedInjectedFragments(
              manager, document, file, range, indicator, it.oldRoot, it.newRoot,
          )
        }
      } finally {
        if (noIncrementalReparse != null) file.putUserData(BlockSupport.DO_NOT_REPARSE_INCREMENTALLY, null)
      }
    }
    indicator.checkCanceled()
    checkCurrent(document, project, file, provider, sequence, manager)
    return PreparedCommit(project, file, document, provider, sequence, oldNode, newText, result, injected, noIncrementalReparse)
  }

  private fun finishPrepared(prepared: PreparedCommit, synchronously: Boolean, reason: Any): Unit = prepared.project.analysisMutation {
    ThreadingAssertions.assertEventDispatchThread()
    val project = prepared.project
    val file = prepared.file
    val document = prepared.document
    val manager = PsiDocumentManager.getInstance(project) as PsiDocumentManagerBase
    checkCurrent(document, project, file, prepared.provider, prepared.sequence, manager)
    val trace = IdeLogConfig.shouldLogInfo()
    val startedAt = if (trace) System.nanoTime() else 0L
    val tracker = if (trace) PsiModificationTracker.getInstance(project) else null
    val languageTracker = tracker?.forLanguage(file.language)
    val psiBefore = tracker?.modificationCount ?: -1L
    val languageBefore = languageTracker?.modificationCount ?: -1L
    var psiAfterApply = psiBefore
    var languageAfterApply = languageBefore
    var applyNs = 0L
    var completed = false
    var applicationFailure: Throwable? = null
    val finish = BooleanRunnable {
      try {
        checkCurrent(document, project, file, prepared.provider, prepared.sequence, manager)
        val applyStartedAt = if (trace) System.nanoTime() else 0L
        try {
          prepared.result?.log?.doActualPsiChange(file)
        } finally {
          if (trace) {
            applyNs = System.nanoTime() - applyStartedAt
            psiAfterApply = tracker!!.modificationCount
            languageAfterApply = languageTracker!!.modificationCount
          }
        }
        check(StringUtil.equals(prepared.oldNode.chars, prepared.newText)) { "Java PSI differs from the target Document after commit" }
        if (prepared.result != null && prepared.noIncrementalReparse != null) {
          document.putUserData(BlockSupport.DO_NOT_REPARSE_INCREMENTALLY, null)
        }
        true
      } catch (failure: Throwable) {
        applicationFailure = failure
        project.invalidateAnalysis(failure)
        throw failure
      }
    }
    try {
      val success = try {
        LiveDocumentCommitAccess.finishCommit(manager, document, listOf(finish), prepared.injected, synchronously, reason)
      } catch (failure: Throwable) {
        throw applicationFailure ?: failure
      }
      applicationFailure?.let { throw it }
      check(success) { "Java Document commit was rejected" }
      if (document.modificationSequence == prepared.sequence) {
        check(manager.isCommitted(document))
        check(manager.getEventsSinceCommit(document).isEmpty())
        check(StringUtil.equals(manager.getLastCommittedText(document), prepared.newText))
      }
      completed = true
    } finally {
      if (trace) {
        KlsLogs.info(
            "Java PSI commit perf: file={}, psi={}, sequence={}, synchronous={}, psiPhysical={}, providerPhysical={}, treeChange={}, totalUs={}, applyUs={}, psiBefore={}, psiAfterApply={}, psiAfterFinish={}, languageBefore={}, languageAfterApply={}, languageAfterFinish={}, completed={}",
            file.liveBackingPath, System.identityHashCode(file), prepared.sequence, synchronously,
            file.isPhysical, prepared.provider.isPhysical, prepared.result != null, (System.nanoTime() - startedAt) / 1_000L,
            applyNs / 1_000L, psiBefore, psiAfterApply, tracker!!.modificationCount,
            languageBefore, languageAfterApply, languageTracker!!.modificationCount, completed,
        )
      }
    }
  }

  private fun checkCurrent(
      document: DocumentEx,
      project: Project,
      file: PsiJavaFile,
      provider: FileViewProvider,
      sequence: Int,
      manager: PsiDocumentManagerBase,
  ) {
    check(!disposed && !project.isDisposed)
    check(document.modificationSequence == sequence) { "Java Document changed during commit preparation" }
    check(documents.getManagedFile(project, document) === file)
    check(file.isValid && file.viewProvider === provider)
    check(manager.getCachedViewProviders(document).singleOrNull() === provider)
  }

  override fun dispose() {
    val tasks = synchronized(lock) {
      disposed = true
      pending.values.toList()
    }
    tasks.forEach(Disposer::dispose)
  }
}
