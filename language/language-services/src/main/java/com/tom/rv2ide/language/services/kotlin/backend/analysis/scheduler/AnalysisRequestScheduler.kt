package com.tom.rv2ide.language.services.kotlin.backend.analysis.scheduler

import com.tom.rv2ide.language.services.kotlin.backend.analysis.analysisExceptionToPropagate
import com.tom.rv2ide.language.services.kotlin.backend.analysis.isRequestCancellation
import com.tom.rv2ide.language.services.kotlin.logging.KlsLogs
import com.tom.rv2ide.progress.ICancelChecker
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionStage
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.PriorityBlockingQueue
import java.util.concurrent.Future
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.nio.file.Path
import java.util.HashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.CancellationException

internal class AnalysisRequestScheduler(
    workerName: String = "acs-kotlin-analysis",
) : AutoCloseable {
  private val closed = AtomicBoolean(false)
  private val requestIds = AtomicLong(0L)
  private val mutationEpochValue = AtomicLong(0L)
  private val queue = PriorityBlockingQueue<AnalysisRequest<*>>()
  private val wakeup = Object()
  private val pending = ConcurrentHashMap<Long, AnalysisRequest<*>>()
  private val deferredRequests = ConcurrentHashMap<Long, AnalysisRequest<*>>()
  @Volatile private var activeRequest: AnalysisRequest<*>? = null
  private val mutationLock = Any()
  private val reservedMutationSequences = HashMap<Path, Long>()
  private val completedMutationSequences = HashMap<Path, Long>()
  private val mutationRoots = linkedSetOf<Path>()
  private val debounceExecutor: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { runnable ->
    Thread(runnable, "$workerName-debounce").apply { isDaemon = true }
  }
  private val worker: Thread = Thread(::runWorker, workerName).apply {
    isDaemon = true
    start()
  }

  fun mutationEpoch(): Long = mutationEpochValue.get()

  fun <T> submitCompletion(action: () -> T): CompletableFuture<T?> = submit(
      kind = AnalysisRequestKind.COMPLETION,
      cancelChecker = ICancelChecker.NOOP,
      action = action,
  )

  fun <T> submit(
      kind: AnalysisRequestKind,
      path: java.nio.file.Path? = null,
      backendGeneration: Long = 0L,
      documentVersion: Int? = null,
      documentRevision: Long? = null,
      cancelChecker: ICancelChecker,
      requiredMutationPaths: Set<Path> = emptySet(),
      mutationPaths: Set<Path> = emptySet(),
      mutationRoots: Set<Path> = emptySet(),
      waitForPendingMutations: Boolean = false,
      action: () -> T,
      cancellableAction: ((ICancelChecker) -> T)? = null,
  ): CompletableFuture<T?> {
    val future = CompletableFuture<T?>()
    if (closed.get()) {
      future.complete(null)
      return future
    }
    val (requiredMutationSequences, reservation) = reserveMutationSequences(
        requiredMutationPaths, mutationPaths, waitForPendingMutations, mutationRoots,
    )
    val requestCancellation = AnalysisRequestCancellation(cancelChecker)
    val request = AnalysisRequest<T>(
        id = requestIds.incrementAndGet(),
        kind = kind,
        path = path,
        backendGeneration = backendGeneration,
        documentVersion = documentVersion,
        documentRevision = documentRevision,
        cancelChecker = requestCancellation,
        requiredMutationSequences = requiredMutationSequences,
        mutationSequences = reservation,
        action = {
          if (closed.get() || future.isCancelled || cancelChecker.isCancelled()) {
            future.complete(null)
            null
          } else {
            try {
              (cancellableAction?.invoke(requestCancellation) ?: action()).also { future.complete(it) }
            } catch (t: Throwable) {
              val propagated = analysisExceptionToPropagate(t, requestCancellation)
              if (propagated != null) {
                future.completeExceptionally(propagated)
                throw propagated
              }
              if (isRequestCancellation(t, requestCancellation)) {
                future.complete(null)
                throw t
              }
              future.completeExceptionally(t)
              null
            }
          }
        },
        cancel = {
           requestCancellation.cancel()
           future.complete(null)
         },
    )
    enqueue(request)
    return future
  }

  fun <T> submitDeferred(
      kind: AnalysisRequestKind,
      path: Path? = null,
      backendGeneration: Long = 0L,
      documentVersion: Int? = null,
      documentRevision: Long? = null,
      cancelChecker: ICancelChecker,
      requiredMutationPaths: Set<Path> = emptySet(),
      mutationPaths: Set<Path> = emptySet(),
      waitForPendingMutations: Boolean = false,
      action: (ICancelChecker) -> CompletionStage<T>,
  ): CompletableFuture<T?> {
    val completion = DeferredMutationCompletion<T>()
    if (closed.get()) {
      completion.cancel()
      return completion.future
    }
    val (requiredMutationSequences, reservation) = reserveMutationSequences(
        requiredMutationPaths, mutationPaths, waitForPendingMutations,
    )
    val requestCancellation = AnalysisRequestCancellation(cancelChecker)
    val request = AnalysisRequest<T>(
        id = requestIds.incrementAndGet(),
        kind = kind,
        path = path,
        backendGeneration = backendGeneration,
        documentVersion = documentVersion,
        documentRevision = documentRevision,
        cancelChecker = requestCancellation,
        requiredMutationSequences = requiredMutationSequences,
        mutationSequences = reservation,
        deferredMutationCompletion = completion,
        action = {
          if (closed.get() || requestCancellation.isCancelled() || completion.future.isCancelled) {
            requestCancellation.cancel()
            completion.cancel()
          } else if (completion.start()) {
            try {
              action(requestCancellation).whenComplete { value, error ->
                if (error == null) {
                  completion.complete(if (requestCancellation.isCancelled()) null else value)
                } else {
                  val propagated = analysisExceptionToPropagate(error, requestCancellation)
                  if (propagated != null) {
                    completion.fail(propagated)
                  } else if (isRequestCancellation(error, requestCancellation)) {
                    completion.complete(null)
                  } else {
                    completion.fail(error)
                  }
                }
              }
            } catch (error: Throwable) {
              val propagated = analysisExceptionToPropagate(error, requestCancellation)
              if (propagated != null) {
                completion.fail(propagated)
                throw propagated
              }
              if (isRequestCancellation(error, requestCancellation)) {
                completion.complete(null)
                throw error
              }
              completion.fail(error)
            }
          }
          null
        },
        cancel = {
          requestCancellation.cancel()
          completion.cancel()
        },
    )
    completion.future.whenComplete { _, _ ->
      if (completion.future.isCancelled) {
        requestCancellation.cancel()
        completion.cancel()
      }
    }
    enqueue(request)
    return completion.future
  }

  private fun reserveMutationSequences(
      requiredMutationPaths: Set<Path>,
      mutationPaths: Set<Path>,
      waitForPendingMutations: Boolean,
      roots: Set<Path> = emptySet(),
  ): Pair<Map<Path, Long>, Map<Path, Long>> = synchronized(mutationLock) {
    val normalizedRoots = roots.map { it.normalize() }.toSet()
    mutationRoots.addAll(normalizedRoots)
    val affected = mutationPaths.mapTo(linkedSetOf()) { it.normalize() }
    affected.addAll(normalizedRoots)
    if (normalizedRoots.isNotEmpty()) {
      affected.addAll(reservedMutationSequences.keys.filter { path -> normalizedRoots.any(path::startsWith) })
    }
    val dependencies = requiredMutationPaths.mapTo(linkedSetOf()) { it.normalize() }
    val requestedPaths = dependencies + affected
    dependencies.addAll(mutationRoots.filter { root -> requestedPaths.any { it.startsWith(root) } })
    val requiredPaths =
        if (waitForPendingMutations) {
          dependencies + reservedMutationSequences
              .filter { (path, sequence) -> sequence > (completedMutationSequences[path] ?: 0L) }
              .keys
        } else {
          dependencies
        }
    val required = requiredPaths
        .map { it.normalize() }
        .distinct()
        .associateWith { reservedMutationSequences[it] ?: completedMutationSequences[it] ?: 0L }
        .toMutableMap()
    val reserved = affected.associateWith { path ->
      val previous = reservedMutationSequences[path] ?: completedMutationSequences[path] ?: 0L
      required.putIfAbsent(path, previous)
      val sequence = previous + 1L
      reservedMutationSequences[path] = sequence
      sequence
    }
    if (reserved.isNotEmpty()) mutationEpochValue.incrementAndGet()
    required to reserved
  }

  private fun enqueue(request: AnalysisRequest<*>) {
    synchronized(wakeup) {
      if (closed.get()) {
        request.cancel()
        return
      }
      pending[request.id] = request
      queue.offer(request)
      wakeup.notifyAll()
    }
  }

  fun <T> schedule(
      delay: Long,
      unit: TimeUnit,
      kind: AnalysisRequestKind,
      path: java.nio.file.Path? = null,
      backendGeneration: Long = 0L,
      documentVersion: Int? = null,
      documentRevision: Long? = null,
      cancelChecker: ICancelChecker,
      requiredMutationPaths: Set<Path> = emptySet(),
      mutationPaths: Set<Path> = emptySet(),
      waitForPendingMutations: Boolean = false,
      action: () -> T,
      cancellableAction: ((ICancelChecker) -> T)? = null,
  ): Pair<CompletableFuture<T?>, Future<*>> {
    val future = CompletableFuture<T?>()
    if (closed.get()) {
      future.complete(null)
      return future to CompletableFuture.completedFuture(null)
    }
    val timer = try {
      debounceExecutor.schedule(
          {
            if (!closed.get()) {
              val submitted = submit(
                  kind = kind,
                  path = path,
                  backendGeneration = backendGeneration,
                  documentVersion = documentVersion,
                  documentRevision = documentRevision,
                  cancelChecker = cancelChecker,
                  requiredMutationPaths = requiredMutationPaths,
                  mutationPaths = mutationPaths,
                  waitForPendingMutations = waitForPendingMutations,
                  action = action,
                  cancellableAction = cancellableAction,
              )
              submitted.whenComplete { value, error ->
                if (error != null) future.completeExceptionally(error) else future.complete(value)
              }
            } else {
              future.complete(null)
            }
          },
          delay,
          unit,
      )
    } catch (_: RejectedExecutionException) {
      future.complete(null)
      CompletableFuture.completedFuture(null)
    }
    return future to timer
  }

  fun cancelDiagnostics(): Set<Path> =
      cancelRequests(predicate = { it.kind == AnalysisRequestKind.DIAGNOSTICS })

  fun cancelRequests(kind: AnalysisRequestKind, backendGeneration: Long): Set<Path> =
      cancelRequests(predicate = { it.kind == kind && it.backendGeneration == backendGeneration })

  fun cancelPendingRequests(kind: AnalysisRequestKind, backendGeneration: Long): Set<Path> =
      cancelRequests(
          predicate = { it.kind == kind && it.backendGeneration == backendGeneration },
          includeActive = false,
      )

  fun cancelAll(): Set<Path> = cancelRequests(predicate = { it.kind != AnalysisRequestKind.COMPLETION })

  private fun cancelRequests(
      predicate: (AnalysisRequest<*>) -> Boolean,
      includeActive: Boolean = true,
  ): Set<Path> {
    val paths = linkedSetOf<Path>()
    val requests = synchronized(wakeup) {
      if (includeActive) {
        (pending.values + deferredRequests.values + listOfNotNull(activeRequest)).distinctBy { it.id }
      } else {
        pending.values.toList()
      }
    }
    requests.filter(predicate).forEach { request ->
      request.path?.let(paths::add)
      request.cancel()
    }
    synchronized(wakeup) { wakeup.notifyAll() }
    return paths
  }

  fun <T> execute(
      kind: AnalysisRequestKind,
      path: java.nio.file.Path? = null,
      backendGeneration: Long = 0L,
      documentVersion: Int? = null,
      documentRevision: Long? = null,
      cancelChecker: ICancelChecker,
      requiredMutationPaths: Set<Path> = emptySet(),
      mutationPaths: Set<Path> = emptySet(),
      action: () -> T,
      cancellableAction: ((ICancelChecker) -> T)? = null,
  ): T? {
    if (Thread.currentThread() === worker) {
      if (closed.get() || cancelChecker.isCancelled()) return null
      return try {
        cancellableAction?.invoke(cancelChecker) ?: action()
      } catch (t: Throwable) {
        val propagated = analysisExceptionToPropagate(t, cancelChecker)
        if (propagated != null) throw propagated
        if (isRequestCancellation(t, cancelChecker)) return null
        null
      }
    }
    return try {
      submit(
          kind = kind,
          path = path,
          backendGeneration = backendGeneration,
          documentVersion = documentVersion,
          documentRevision = documentRevision,
          cancelChecker = cancelChecker,
          requiredMutationPaths = requiredMutationPaths,
          mutationPaths = mutationPaths,
          action = action,
          cancellableAction = cancellableAction,
      ).join()
    } catch (t: Throwable) {
      val propagated = analysisExceptionToPropagate(t, cancelChecker)
      if (propagated != null) throw propagated
      if (isRequestCancellation(t, cancelChecker)) return null
      KlsLogs.warn("Kotlin Analysis request execution failed", t)
      null
    }
  }

  override fun close() {
    if (!closed.compareAndSet(false, true)) {
      return
    }
    debounceExecutor.shutdownNow()
    val requests = synchronized(wakeup) {
      val current = (pending.values + deferredRequests.values + listOfNotNull(activeRequest))
          .distinctBy { it.id }
      pending.clear()
      deferredRequests.clear()
      queue.clear()
      wakeup.notifyAll()
      current
    }
    requests.forEach { request ->
      request.cancel()
      request.deferredMutationCompletion?.cancelAndSettle()
    }
    worker.interrupt()
  }

  private fun runWorker() {
    while (!closed.get()) {
      val request = takeExecutableRequest()
      if (request == null) return
      try {
        if (request.cancelChecker.isCancelled()) {
          request.cancel()
        } else {
          request.action()
        }
      } catch (_: CancellationException) {
        Unit
      } catch (t: Throwable) {
        KlsLogs.warn(
            "Kotlin Analysis scheduler: action=request-failed, id={}, kind={}, path={}, generation={}",
            request.id,
            request.kind,
            request.path,
            request.backendGeneration,
            t,
        )
      } finally {
        val completion = request.deferredMutationCompletion
        if (completion == null) {
          completeMutationSequences(request.mutationSequences)
        } else {
          completion.settled.whenComplete { _, _ ->
            completeMutationSequences(request.mutationSequences)
            deferredRequests.remove(request.id)
          }
        }
        synchronized(wakeup) { activeRequest = null }
      }
    }
  }

  private fun takeExecutableRequest(): AnalysisRequest<*>? {
    while (!closed.get()) {
      val candidate = queue
          .toList()
          .sorted()
          .firstOrNull { isExecutable(it) }
      synchronized(wakeup) {
        if (closed.get()) return null
        if (candidate != null && queue.remove(candidate)) {
          pending.remove(candidate.id)
          activeRequest = candidate
          if (candidate.deferredMutationCompletion != null) deferredRequests[candidate.id] = candidate
          return candidate
        }
        if (queue.none { isExecutable(it) }) {
          try {
            wakeup.wait()
          } catch (_: InterruptedException) {
            if (closed.get()) return null
          }
        }
      }
    }
    return null
  }

  private fun isExecutable(request: AnalysisRequest<*>): Boolean =
      request.requiredMutationSequences.all { (path, sequence) ->
        synchronized(mutationLock) {
          (completedMutationSequences[path] ?: 0L) >= sequence
        }
      }

  private fun completeMutationSequences(sequences: Map<Path, Long>) {
    if (sequences.isEmpty()) return
    synchronized(mutationLock) {
      sequences.forEach { (path, sequence) ->
        val current = completedMutationSequences[path] ?: 0L
        if (sequence > current) completedMutationSequences[path] = sequence
        if ((completedMutationSequences[path] ?: 0L) >= (reservedMutationSequences[path] ?: 0L)) {
          mutationRoots.remove(path)
        }
      }
    }
    synchronized(wakeup) { wakeup.notifyAll() }
  }
}
