package com.tom.rv2ide.language.services.kotlin.backend.analysis.scheduler

import com.tom.rv2ide.progress.ICancelChecker
import java.nio.file.Path
import java.util.concurrent.CancellationException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AnalysisRequestSchedulerTest {

  @Test
  fun cancelledGenerationRequestDoesNotBlockLaterMutation() {
    val scheduler = AnalysisRequestScheduler("acs-kotlin-analysis-test")
    val path = Path.of("/project/Main.kt")
    val gateEntered = CountDownLatch(1)
    val gateRelease = CountDownLatch(1)
    val laterExecuted = CountDownLatch(1)
    try {
      scheduler.submit(
          kind = AnalysisRequestKind.SEMANTIC,
          path = path,
          backendGeneration = 1L,
          cancelChecker = ICancelChecker.NOOP,
          action = {
            gateEntered.countDown()
            assertTrue(gateRelease.await(2, TimeUnit.SECONDS))
            Unit
          },
      )
      assertTrue(gateEntered.await(2, TimeUnit.SECONDS))

      scheduler.submit(
          kind = AnalysisRequestKind.INDEXING,
          path = path,
          backendGeneration = 1L,
          cancelChecker = ICancelChecker.NOOP,
          mutationPaths = setOf(path),
          action = {},
      )
      scheduler.cancelRequests(AnalysisRequestKind.INDEXING, 1L)

      gateRelease.countDown()
      scheduler.submit(
          kind = AnalysisRequestKind.INDEXING,
          path = path,
          backendGeneration = 2L,
          cancelChecker = ICancelChecker.NOOP,
          mutationPaths = setOf(path),
          action = {
            laterExecuted.countDown()
            Unit
          },
      )

      assertTrue(laterExecuted.await(2, TimeUnit.SECONDS))
    } finally {
      gateRelease.countDown()
      scheduler.close()
    }
  }
  @Test
  fun closeCancelsPendingRequestWithoutExecutingAction() {
    val scheduler = AnalysisRequestScheduler("acs-kotlin-analysis-close-test")
    val gateEntered = CountDownLatch(1)
    val gateRelease = CountDownLatch(1)
    val executed = AtomicBoolean(false)
    try {
      scheduler.submit(
          kind = AnalysisRequestKind.SEMANTIC,
          cancelChecker = ICancelChecker.NOOP,
          action = {
            gateEntered.countDown()
            try {
              gateRelease.await(2, TimeUnit.SECONDS)
            } catch (_: InterruptedException) {
            }
            Unit
          },
      )
      assertTrue(gateEntered.await(2, TimeUnit.SECONDS))

      val future = scheduler.submit(
          kind = AnalysisRequestKind.INDEXING,
          backendGeneration = 1L,
          cancelChecker = ICancelChecker.NOOP,
          action = {
            executed.set(true)
            Unit
          },
      )
      scheduler.close()
      gateRelease.countDown()

      assertTrue(future.isDone)
      assertNull(future.join())
      assertFalse(executed.get())
    } finally {
      gateRelease.countDown()
      scheduler.close()
    }
  }

  @Test
  fun cancellingActiveCancellableRequestReleasesMutationFence() {
    val scheduler = AnalysisRequestScheduler("acs-kotlin-analysis-active-cancel-test")
    val path = Path.of("/project/Main.kt")
    val entered = CountDownLatch(1)
    val laterExecuted = CountDownLatch(1)
    try {
      scheduler.submit(
          kind = AnalysisRequestKind.SEMANTIC,
          path = path,
          backendGeneration = 1L,
          cancelChecker = ICancelChecker.NOOP,
          mutationPaths = setOf(path),
          cancellableAction = { cancelChecker ->
            entered.countDown()
            while (!cancelChecker.isCancelled()) {
              try {
                Thread.sleep(20)
              } catch (_: InterruptedException) {
              }
            }
            Unit
          },
          action = { Unit },
      )
      assertTrue(entered.await(2, TimeUnit.SECONDS))

      scheduler.submit(
          kind = AnalysisRequestKind.INDEXING,
          path = path,
          backendGeneration = 2L,
          cancelChecker = ICancelChecker.NOOP,
          requiredMutationPaths = setOf(path),
          action = {
            laterExecuted.countDown()
            Unit
          },
      )

      scheduler.cancelRequests(AnalysisRequestKind.SEMANTIC, 1L)

      assertTrue(laterExecuted.await(2, TimeUnit.SECONDS))
    } finally {
      scheduler.close()
    }
  }

  @Test
  fun platformExceptionCompletesFutureExceptionallyAndJoinPreservesCause() {
    val scheduler = AnalysisRequestScheduler("acs-kotlin-analysis-platform-exception-test")
    val failure = indexNotReadyException()
    try {
      val future = scheduler.submit(
          kind = AnalysisRequestKind.SEMANTIC,
          cancelChecker = ICancelChecker.NOOP,
          action = { throw failure },
      )
      try {
        future.join()
        error("expected platform exception")
      } catch (error: CompletionException) {
        assertEquals(failure, error.cause)
      }

      val uncancelled = scheduler.submit(
          kind = AnalysisRequestKind.SEMANTIC,
          cancelChecker = ICancelChecker.NOOP,
          action = { throw CancellationException() },
      )
      try {
        uncancelled.join()
        error("expected uncancelled cancellation to propagate")
      } catch (error: CancellationException) {
        assertTrue(uncancelled.isCompletedExceptionally)
      }

      val cancelled = ICancelChecker.Default()
      cancelled.cancel()
      val request = scheduler.submit(
          kind = AnalysisRequestKind.SEMANTIC,
          cancelChecker = cancelled,
          action = { throw CancellationException() },
      )
      assertNull(request.get(2, TimeUnit.SECONDS))
    } finally {
      scheduler.close()
    }
  }

  private fun indexNotReadyException(): RuntimeException {
    val constructor = org.jetbrains.kotlin.com.intellij.openapi.project.IndexNotReadyException::class.java
        .getDeclaredConstructor(Throwable::class.java, Throwable::class.java)
        .apply { isAccessible = true }
    return constructor.newInstance(null, null)
  }

  @Test
  fun closeIsIdempotent() {
    val scheduler = AnalysisRequestScheduler("acs-kotlin-analysis-repeat-close-test")

    scheduler.close()
    scheduler.close()

    val future = scheduler.submit(
        kind = AnalysisRequestKind.INDEXING,
        cancelChecker = ICancelChecker.NOOP,
        action = { error("closed scheduler executed a request") },
    )

    assertTrue(future.isDone)
    assertNull(future.join())
  }

  @Test
  fun requestKindsExecuteInPriorityOrderWhenSubmittedBeforeWorkerRelease() {
    val scheduler = AnalysisRequestScheduler("acs-kotlin-analysis-priority-test")
    val gateEntered = CountDownLatch(1)
    val gateRelease = CountDownLatch(1)
    val executionOrder = mutableListOf<AnalysisRequestKind>()
    val completed = CountDownLatch(4)
    try {
      scheduler.submit(
          kind = AnalysisRequestKind.INDEXING,
          cancelChecker = ICancelChecker.NOOP,
          action = {
            gateEntered.countDown()
            assertTrue(gateRelease.await(2, TimeUnit.SECONDS))
            synchronized(executionOrder) { executionOrder += AnalysisRequestKind.INDEXING }
            completed.countDown()
            Unit
          },
      )
      assertTrue(gateEntered.await(2, TimeUnit.SECONDS))

      listOf(
          AnalysisRequestKind.DIAGNOSTICS,
          AnalysisRequestKind.COMMAND,
          AnalysisRequestKind.SEMANTIC,
      ).forEach { kind ->
        scheduler.submit(
            kind = kind,
            cancelChecker = ICancelChecker.NOOP,
            action = {
              synchronized(executionOrder) { executionOrder += kind }
              completed.countDown()
              Unit
            },
        )
      }
      gateRelease.countDown()

      assertTrue(completed.await(2, TimeUnit.SECONDS))
      assertEquals(
          listOf(
              AnalysisRequestKind.INDEXING,
              AnalysisRequestKind.SEMANTIC,
              AnalysisRequestKind.COMMAND,
              AnalysisRequestKind.DIAGNOSTICS,
          ),
          executionOrder,
      )
    } finally {
      gateRelease.countDown()
      scheduler.close()
    }
  }

  @Test
  fun deferredMutationKeepsFenceUntilCompletionWithoutBlockingWorker() {
    val scheduler = AnalysisRequestScheduler("acs-deferred-fence-test")
    val path = Path.of("/project/Main.java")
    val stage = CompletableFuture<String>()
    val started = CountDownLatch(1)
    try {
      val mutation = scheduler.submitDeferred(
          kind = AnalysisRequestKind.INDEXING,
          path = path,
          cancelChecker = ICancelChecker.NOOP,
          mutationPaths = setOf(path),
          action = {
            started.countDown()
            stage
          },
      )
      assertEquals(1L, scheduler.mutationEpoch())
      assertTrue(started.await(2, TimeUnit.SECONDS))
      val query = scheduler.submit(
          kind = AnalysisRequestKind.SEMANTIC,
          cancelChecker = ICancelChecker.NOOP,
          requiredMutationPaths = setOf(path),
          action = { "query" },
      )
      val globalQuery = scheduler.submit(
          kind = AnalysisRequestKind.COMMAND,
          cancelChecker = ICancelChecker.NOOP,
          waitForPendingMutations = true,
          action = { "global" },
      )
      assertWorkerAvailable(scheduler)
      assertFalse(mutation.isDone)
      assertFalse(query.isDone)
      assertFalse(globalQuery.isDone)

      stage.complete("committed")

      assertEquals("committed", mutation.get(2, TimeUnit.SECONDS))
      assertEquals("query", query.get(2, TimeUnit.SECONDS))
      assertEquals("global", globalQuery.get(2, TimeUnit.SECONDS))
      assertEquals(1L, scheduler.mutationEpoch())
    } finally {
      scheduler.close()
    }
  }

  @Test
  fun deferredMutationsSerializeNormalizedPathsAndAllowIndependentCompletion() {
    val scheduler = AnalysisRequestScheduler("acs-deferred-path-order-test")
    val path = Path.of("/project/Main.java")
    val alias = Path.of("/project/source/../Main.java")
    val otherPath = Path.of("/project/Other.java")
    val firstStage = CompletableFuture<String>()
    val secondStage = CompletableFuture<String>()
    val otherStage = CompletableFuture<String>()
    val secondStarted = AtomicBoolean(false)
    try {
      val first = scheduler.submitDeferred(
          kind = AnalysisRequestKind.INDEXING,
          cancelChecker = ICancelChecker.NOOP,
          mutationPaths = setOf(path),
          action = { firstStage },
      )
      val second = scheduler.submitDeferred(
          kind = AnalysisRequestKind.SEMANTIC,
          cancelChecker = ICancelChecker.NOOP,
          mutationPaths = setOf(alias),
          action = {
            secondStarted.set(true)
            secondStage
          },
      )
      val other = scheduler.submitDeferred(
          kind = AnalysisRequestKind.INDEXING,
          cancelChecker = ICancelChecker.NOOP,
          mutationPaths = setOf(otherPath),
          action = { otherStage },
      )
      val query = scheduler.submit(
          kind = AnalysisRequestKind.SEMANTIC,
          cancelChecker = ICancelChecker.NOOP,
          requiredMutationPaths = setOf(path, otherPath),
          action = { "both" },
      )
      assertWorkerAvailable(scheduler)
      assertFalse(secondStarted.get())
      assertEquals(3L, scheduler.mutationEpoch())

      otherStage.complete("other")
      assertEquals("other", other.get(2, TimeUnit.SECONDS))
      assertWorkerAvailable(scheduler)
      assertFalse(query.isDone)
      assertFalse(secondStarted.get())

      firstStage.complete("first")
      assertEquals("first", first.get(2, TimeUnit.SECONDS))
      assertWorkerAvailable(scheduler)
      assertTrue(secondStarted.get())
      assertFalse(query.isDone)

      secondStage.complete("second")
      assertEquals("second", second.get(2, TimeUnit.SECONDS))
      assertEquals("both", query.get(2, TimeUnit.SECONDS))
    } finally {
      scheduler.close()
    }
  }

  @Test
  fun cancellingDeferredRequestWaitsForStageToSettle() {
    val scheduler = AnalysisRequestScheduler("acs-deferred-request-cancel-test")
    val path = Path.of("/project/Main.java")
    val stage = CompletableFuture<String>()
    val cancellation = AtomicReference<ICancelChecker>()
    try {
      val mutation = scheduler.submitDeferred(
          kind = AnalysisRequestKind.INDEXING,
          path = path,
          backendGeneration = 1L,
          cancelChecker = ICancelChecker.NOOP,
          mutationPaths = setOf(path),
          action = {
            cancellation.set(it)
            stage
          },
      )
      assertWorkerAvailable(scheduler)
      assertTrue(scheduler.cancelPendingRequests(AnalysisRequestKind.INDEXING, 1L).isEmpty())
      assertFalse(mutation.isDone)
      assertEquals(setOf(path), scheduler.cancelRequests(AnalysisRequestKind.INDEXING, 1L))
      assertNull(mutation.get(2, TimeUnit.SECONDS))
      assertTrue(cancellation.get().isCancelled())
      assertFalse(stage.isDone)
      val later = scheduler.submit(
          kind = AnalysisRequestKind.SEMANTIC,
          cancelChecker = ICancelChecker.NOOP,
          mutationPaths = setOf(path),
          action = { "later" },
      )
      assertWorkerAvailable(scheduler)
      assertFalse(later.isDone)

      stage.complete("late value")

      assertEquals("later", later.get(2, TimeUnit.SECONDS))
      assertNull(mutation.join())
    } finally {
      scheduler.close()
    }
  }

  @Test
  fun cancellingDeferredFutureKeepsFenceUntilStageAcknowledgesCancellation() {
    val scheduler = AnalysisRequestScheduler("acs-deferred-future-cancel-test")
    val path = Path.of("/project/Main.java")
    val stage = CompletableFuture<Unit>()
    val cancellation = AtomicReference<ICancelChecker>()
    try {
      val mutation = scheduler.submitDeferred(
          kind = AnalysisRequestKind.INDEXING,
          cancelChecker = ICancelChecker.NOOP,
          mutationPaths = setOf(path),
          action = {
            cancellation.set(it)
            stage
          },
      )
      assertWorkerAvailable(scheduler)
      assertTrue(mutation.cancel(false))
      assertTrue(cancellation.get().isCancelled())
      assertFalse(stage.isDone)
      val query = scheduler.submit(
          kind = AnalysisRequestKind.SEMANTIC,
          cancelChecker = ICancelChecker.NOOP,
          requiredMutationPaths = setOf(path),
          action = { "query" },
      )
      assertWorkerAvailable(scheduler)
      assertFalse(query.isDone)

      stage.completeExceptionally(CancellationException())

      assertEquals("query", query.get(2, TimeUnit.SECONDS))
      assertTrue(mutation.isCancelled)
    } finally {
      scheduler.close()
    }
  }

  @Test
  fun cancelledQueuedDeferredMutationDoesNotSkipEarlierSequence() {
    val scheduler = AnalysisRequestScheduler("acs-deferred-queued-cancel-test")
    val path = Path.of("/project/Main.java")
    val stage = CompletableFuture<Unit>()
    val cancelledExecuted = AtomicBoolean(false)
    try {
      val first = scheduler.submitDeferred(
          kind = AnalysisRequestKind.INDEXING,
          cancelChecker = ICancelChecker.NOOP,
          mutationPaths = setOf(path),
          action = { stage },
      )
      assertWorkerAvailable(scheduler)
      val cancelled = scheduler.submitDeferred(
          kind = AnalysisRequestKind.SEMANTIC,
          path = path,
          backendGeneration = 2L,
          cancelChecker = ICancelChecker.NOOP,
          mutationPaths = setOf(path),
          action = {
            cancelledExecuted.set(true)
            CompletableFuture.completedFuture(Unit)
          },
      )
      assertEquals(setOf(path), scheduler.cancelPendingRequests(AnalysisRequestKind.SEMANTIC, 2L))
      assertNull(cancelled.get(2, TimeUnit.SECONDS))
      val query = scheduler.submit(
          kind = AnalysisRequestKind.SEMANTIC,
          cancelChecker = ICancelChecker.NOOP,
          requiredMutationPaths = setOf(path),
          action = { "query" },
      )
      assertWorkerAvailable(scheduler)
      assertFalse(query.isDone)
      assertFalse(cancelledExecuted.get())

      stage.complete(Unit)

      assertEquals(Unit, first.get(2, TimeUnit.SECONDS))
      assertEquals("query", query.get(2, TimeUnit.SECONDS))
      assertFalse(cancelledExecuted.get())
    } finally {
      scheduler.close()
    }
  }

  @Test
  fun deferredStageFailurePreservesCauseAndReleasesFence() {
    val scheduler = AnalysisRequestScheduler("acs-deferred-stage-failure-test")
    val path = Path.of("/project/Main.java")
    try {
      listOf(IllegalStateException("finish failed"), indexNotReadyException()).forEach { failure ->
        val stage = CompletableFuture<Unit>()
        val mutation = scheduler.submitDeferred(
            kind = AnalysisRequestKind.INDEXING,
            cancelChecker = ICancelChecker.NOOP,
            mutationPaths = setOf(path),
            action = { stage },
        )
        val query = scheduler.submit(
            kind = AnalysisRequestKind.SEMANTIC,
            cancelChecker = ICancelChecker.NOOP,
            requiredMutationPaths = setOf(path),
            action = { "query" },
        )
        assertWorkerAvailable(scheduler)
        assertFalse(query.isDone)

        stage.completeExceptionally(CompletionException(failure))

        try {
          mutation.join()
          error("expected deferred failure")
        } catch (error: CompletionException) {
          assertEquals(failure, error.cause)
        }
        assertEquals("query", query.get(2, TimeUnit.SECONDS))
      }
    } finally {
      scheduler.close()
    }
  }

  @Test
  fun deferredStartFailureAndCompletedStageReleaseFences() {
    val scheduler = AnalysisRequestScheduler("acs-deferred-start-failure-test")
    val path = Path.of("/project/Main.java")
    val failure = IllegalStateException("start failed")
    try {
      val failed = scheduler.submitDeferred<Unit>(
          kind = AnalysisRequestKind.INDEXING,
          cancelChecker = ICancelChecker.NOOP,
          mutationPaths = setOf(path),
          action = { throw failure },
      )
      val completed = scheduler.submitDeferred(
          kind = AnalysisRequestKind.SEMANTIC,
          cancelChecker = ICancelChecker.NOOP,
          mutationPaths = setOf(path),
          action = { CompletableFuture.completedFuture("completed") },
      )
      val query = scheduler.submit(
          kind = AnalysisRequestKind.SEMANTIC,
          cancelChecker = ICancelChecker.NOOP,
          requiredMutationPaths = setOf(path),
          action = { "query" },
      )
      try {
        failed.join()
        error("expected start failure")
      } catch (error: CompletionException) {
        assertEquals(failure, error.cause)
      }
      assertEquals("completed", completed.get(2, TimeUnit.SECONDS))
      assertEquals("query", query.get(2, TimeUnit.SECONDS))
      assertEquals(2L, scheduler.mutationEpoch())
    } finally {
      scheduler.close()
    }
  }

  @Test
  fun closeCancelsDeferredRequestAndQueuedDependentRequest() {
    val scheduler = AnalysisRequestScheduler("acs-deferred-close-test")
    val path = Path.of("/project/Main.java")
    val stage = CompletableFuture<String>()
    val cancellation = AtomicReference<ICancelChecker>()
    val queried = AtomicBoolean(false)
    try {
      val mutation = scheduler.submitDeferred(
          kind = AnalysisRequestKind.INDEXING,
          cancelChecker = ICancelChecker.NOOP,
          mutationPaths = setOf(path),
          action = {
            cancellation.set(it)
            stage
          },
      )
      val query = scheduler.submit(
          kind = AnalysisRequestKind.SEMANTIC,
          cancelChecker = ICancelChecker.NOOP,
          requiredMutationPaths = setOf(path),
          action = { queried.set(true) },
      )
      assertWorkerAvailable(scheduler)

      scheduler.close()
      scheduler.close()

      assertNull(mutation.get(2, TimeUnit.SECONDS))
      assertNull(query.get(2, TimeUnit.SECONDS))
      assertTrue(cancellation.get().isCancelled())
      assertFalse(queried.get())
      stage.complete("late value")
      assertNull(mutation.join())
      val rejected = scheduler.submitDeferred<Unit>(
          kind = AnalysisRequestKind.INDEXING,
          cancelChecker = ICancelChecker.NOOP,
          action = { error("closed scheduler started deferred work") },
      )
      assertNull(rejected.get(2, TimeUnit.SECONDS))
    } finally {
      scheduler.close()
    }
  }

  @Test
  fun rootMutationOrdersExistingAndNewDescendantsWithoutBlockingOtherRoots() {
    val scheduler = AnalysisRequestScheduler("acs-root-mutation-test")
    val root = Path.of("/project/source")
    val child = root.resolve("Main.java")
    val stage = CompletableFuture<Unit>()
    val directoryEntered = CountDownLatch(1)
    val directoryRelease = CountDownLatch(1)
    val existingExecuted = AtomicBoolean(false)
    val newExecuted = AtomicBoolean(false)
    try {
      scheduler.submitDeferred(
          kind = AnalysisRequestKind.INDEXING,
          cancelChecker = ICancelChecker.NOOP,
          mutationPaths = setOf(child),
          action = { stage },
      )
      assertWorkerAvailable(scheduler)
      val directory = scheduler.submit(
          kind = AnalysisRequestKind.INDEXING,
          cancelChecker = ICancelChecker.NOOP,
          mutationRoots = setOf(root),
          action = {
            directoryEntered.countDown()
            check(directoryRelease.await(2, TimeUnit.SECONDS))
          },
      )
      val existing = scheduler.submit(
          kind = AnalysisRequestKind.SEMANTIC,
          cancelChecker = ICancelChecker.NOOP,
          mutationPaths = setOf(child),
          action = { existingExecuted.set(true) },
      )
      val newChild = scheduler.submitDeferred(
          kind = AnalysisRequestKind.SEMANTIC,
          cancelChecker = ICancelChecker.NOOP,
          mutationPaths = setOf(root.resolve("New.java")),
          action = {
            newExecuted.set(true)
            CompletableFuture.completedFuture(Unit)
          },
      )
      assertWorkerAvailable(scheduler)
      assertEquals(1L, directoryEntered.count)
      assertFalse(existingExecuted.get())
      assertFalse(newExecuted.get())
      stage.complete(Unit)
      assertTrue(directoryEntered.await(2, TimeUnit.SECONDS))
      assertFalse(existingExecuted.get())
      assertFalse(newExecuted.get())
      directoryRelease.countDown()
      directory.get(2, TimeUnit.SECONDS)
      existing.get(2, TimeUnit.SECONDS)
      newChild.get(2, TimeUnit.SECONDS)
      assertTrue(existingExecuted.get())
      assertTrue(newExecuted.get())
      assertEquals(4L, scheduler.mutationEpoch())
    } finally {
      directoryRelease.countDown()
      scheduler.close()
    }
  }

  @Test
  fun completionSurvivesCancelAllAndRunsBeforeDependentRequests() {
    val scheduler = AnalysisRequestScheduler("acs-completion-cancel-all-test")
    val path = Path.of("/project/Main.java")
    val stage = CompletableFuture<Unit>()
    val gateEntered = CountDownLatch(1)
    val gateRelease = CountDownLatch(1)
    try {
      scheduler.submitDeferred(
          kind = AnalysisRequestKind.INDEXING,
          cancelChecker = ICancelChecker.NOOP,
          mutationPaths = setOf(path),
          action = { stage },
      )
      assertWorkerAvailable(scheduler)
      scheduler.submit(
          kind = AnalysisRequestKind.SEMANTIC,
          cancelChecker = ICancelChecker.NOOP,
          action = {
            gateEntered.countDown()
            check(gateRelease.await(2, TimeUnit.SECONDS))
          },
      )
      assertTrue(gateEntered.await(2, TimeUnit.SECONDS))
      val completion = scheduler.submitCompletion {
        stage.complete(Unit)
        "finished"
      }
      scheduler.cancelAll()
      val dependent = scheduler.submit(
          kind = AnalysisRequestKind.SEMANTIC,
          cancelChecker = ICancelChecker.NOOP,
          requiredMutationPaths = setOf(path),
          action = { "dependent" },
      )
      gateRelease.countDown()
      assertEquals("finished", completion.get(2, TimeUnit.SECONDS))
      assertEquals("dependent", dependent.get(2, TimeUnit.SECONDS))
      assertEquals(1L, scheduler.mutationEpoch())
    } finally {
      gateRelease.countDown()
      scheduler.close()
    }
  }

  private fun assertWorkerAvailable(scheduler: AnalysisRequestScheduler) {
    assertEquals(
        "available",
        scheduler.submit(
            kind = AnalysisRequestKind.INDEXING,
            cancelChecker = ICancelChecker.NOOP,
            action = { "available" },
        ).get(2, TimeUnit.SECONDS),
    )
  }

  @Test
  fun waitForPendingMutationsRunsQueuedMutationBeforeReferences() {
    val scheduler = AnalysisRequestScheduler("acs-kotlin-analysis-pending-mutation-test")
    val path = Path.of("/project/Main.kt")
    val gateEntered = CountDownLatch(1)
    val gateRelease = CountDownLatch(1)
    val executionOrder = mutableListOf<String>()
    val referencesExecuted = CountDownLatch(1)
    try {
      scheduler.submit(
          kind = AnalysisRequestKind.SEMANTIC,
          path = path,
          cancelChecker = ICancelChecker.NOOP,
          action = {
            gateEntered.countDown()
            assertTrue(gateRelease.await(2, TimeUnit.SECONDS))
            Unit
          },
      )
      assertTrue(gateEntered.await(2, TimeUnit.SECONDS))

      scheduler.submit(
          kind = AnalysisRequestKind.INDEXING,
          path = path,
          cancelChecker = ICancelChecker.NOOP,
          mutationPaths = setOf(path),
          action = {
            synchronized(executionOrder) { executionOrder += "mutation" }
            Unit
          },
      )
      scheduler.submit(
          kind = AnalysisRequestKind.COMMAND,
          path = path,
          cancelChecker = ICancelChecker.NOOP,
          waitForPendingMutations = true,
          action = {
            synchronized(executionOrder) { executionOrder += "references" }
            referencesExecuted.countDown()
            Unit
          },
      )

      gateRelease.countDown()

      assertTrue(referencesExecuted.await(2, TimeUnit.SECONDS))
      assertEquals(listOf("mutation", "references"), executionOrder)
    } finally {
      gateRelease.countDown()
      scheduler.close()
    }
  }

}
