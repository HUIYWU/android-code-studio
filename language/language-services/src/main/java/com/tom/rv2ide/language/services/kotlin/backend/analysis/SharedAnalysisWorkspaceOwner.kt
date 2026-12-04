package com.tom.rv2ide.language.services.kotlin.backend.analysis

import com.tom.rv2ide.language.services.java.diagnostics.JavaDiagnosticsInterop
import com.tom.rv2ide.language.services.interop.JavaPsiInterop
import com.tom.rv2ide.language.services.java.interop.JavaPsiServiceInterop
import com.tom.rv2ide.language.services.kotlin.backend.analysis.environment.LiveAnalysisEnvironment
import com.tom.rv2ide.language.services.kotlin.backend.analysis.scheduler.AnalysisApiGuard
import com.tom.rv2ide.progress.ICancelChecker
import com.tom.rv2ide.language.services.kotlin.classpath.KotlinProjectClasspathProvider
import com.tom.rv2ide.projects.IWorkspace
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Owns the shared Analysis environments used by Kotlin and Java features.
 *
 * A normal acquire reuses the environment for the same workspace and increments its lease count. A
 * fresh acquire always starts a new environment, which lets the backend replace the environment
 * during a refresh without reusing the old PSI project. The Java interop slot always points at the
 * most recently registered environment; releasing an older environment does not clear it.
 */
internal object SharedAnalysisWorkspaceOwner {
  internal class Lease
  internal constructor(
      internal val environment: LiveAnalysisEnvironment?,
      internal val failure: Throwable?,
      internal val failureReason: String?,
  ) : AutoCloseable {
    private val released = AtomicBoolean(false)

    override fun close() {
      if (!released.compareAndSet(false, true)) return
      SharedAnalysisWorkspaceOwner.release(this)
    }
  }

  private class State(
      val workspace: IWorkspace?,
      val environment: LiveAnalysisEnvironment,
      var leases: Int,
  )

  private val lock = Any()
  private val states = mutableListOf<State>()
  private var registered: LiveAnalysisEnvironment? = null

  fun acquire(
      classpathProvider: KotlinProjectClasspathProvider,
      intellijPluginRoot: String,
      fresh: Boolean,
  ): Lease = AnalysisApiGuard.withAccess(ICancelChecker.NOOP) {
    synchronized(lock) {
      if (!fresh) {
        val reusable = states.lastOrNull {
          it.workspace === classpathProvider.workspace && it.environment.isAvailable
        }
        if (reusable != null) {
          reusable.leases++
          return@synchronized Lease(reusable.environment, null, null)
        }
      }
      val created = LiveAnalysisEnvironment(classpathProvider, intellijPluginRoot)
      if (!created.start()) {
        val failure = created.startFailure
        val reason = created.startFailureReason
        created.close()
        return@synchronized Lease(null, failure, reason)
      }
      states += State(classpathProvider.workspace, created, 1)
      updateRegistration()
      Lease(created, null, null)
    }
  }

  fun invalidate(environment: LiveAnalysisEnvironment, failure: Throwable) {
    AnalysisApiGuard.withAccess(ICancelChecker.NOOP) {
      environment.invalidate(failure)
      synchronized(lock) {
        updateRegistration()
      }
    }
  }

  private fun updateRegistration() {
    val current = states.lastOrNull { it.environment.isAvailable }?.environment
    if (registered === current) return
    registered?.let {
      JavaPsiInterop.unregister(it.javaPsiResolver)
      JavaPsiServiceInterop.unregister(it.javaServicePsiResolver)
      JavaDiagnosticsInterop.unregister(it.javaDiagnosticsResolver)
    }
    current?.let {
      JavaPsiInterop.register(it.javaPsiResolver)
      JavaPsiServiceInterop.register(it.javaServicePsiResolver)
      JavaDiagnosticsInterop.register(it.javaDiagnosticsResolver)
    }
    registered = current
  }

  private fun release(lease: Lease) {
    AnalysisApiGuard.withAccess(ICancelChecker.NOOP) {
      val environment = synchronized(lock) {
        val current = lease.environment ?: return@synchronized null
        val index = states.indexOfFirst { it.environment === current }
        if (index < 0) return@synchronized null
        val state = states[index]
        state.leases--
        if (state.leases > 0) return@synchronized null
        states.removeAt(index)
        updateRegistration()
        current
      }
      environment?.close()
    }
  }
}