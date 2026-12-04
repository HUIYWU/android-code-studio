package com.tom.rv2ide.language.services.kotlin.backend.analysis.scheduler

import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.atomic.AtomicReference

internal enum class AnalysisRequestKind(val rank: Int) {
  COMPLETION(-1),
  SEMANTIC(0),
  COMMAND(1),
  DIAGNOSTICS(2),
  INDEXING(3),
}

internal class DeferredMutationCompletion<T> {
  private enum class State { QUEUED, STARTED, SETTLED }

  val future = CompletableFuture<T?>()
  val settled = CompletableFuture<Unit>()
  private val state = AtomicReference(State.QUEUED)

  fun start(): Boolean = state.compareAndSet(State.QUEUED, State.STARTED)

  fun complete(value: T?) {
    settle(value, null)
  }

  fun fail(error: Throwable) {
    settle(null, error)
  }

  fun cancel() {
    if (state.compareAndSet(State.QUEUED, State.SETTLED)) {
      settled.complete(Unit)
      future.complete(null)
    } else if (state.get() == State.STARTED) {
      future.complete(null)
    }
  }

  fun cancelAndSettle() {
    if (state.getAndSet(State.SETTLED) == State.SETTLED) return
    settled.complete(Unit)
    future.complete(null)
  }

  private fun settle(value: T?, error: Throwable?) {
    if (!state.compareAndSet(State.STARTED, State.SETTLED)) return
    settled.complete(Unit)
    if (error == null) future.complete(value) else future.completeExceptionally(error)
  }
}

internal class AnalysisRequest<T>(
    val id: Long,
    val kind: AnalysisRequestKind,
    val path: Path?,
    val backendGeneration: Long,
    val documentVersion: Int?,
    val documentRevision: Long?,
    val cancelChecker: AnalysisRequestCancellation,
    val requiredMutationSequences: Map<Path, Long> = emptyMap(),
    val mutationSequences: Map<Path, Long> = emptyMap(),
    val deferredMutationCompletion: DeferredMutationCompletion<T>? = null,
    val action: () -> T?,
    val cancel: () -> Unit = {},
) : Comparable<AnalysisRequest<*>> {
  override fun compareTo(other: AnalysisRequest<*>): Int {
    val kindComparison = kind.rank.compareTo(other.kind.rank)
    return if (kindComparison != 0) kindComparison else id.compareTo(other.id)
  }
}
