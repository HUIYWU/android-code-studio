package com.tom.rv2ide.language.services.kotlin.backend.analysis.environment

import org.jetbrains.kotlin.com.intellij.openapi.project.Project
import org.jetbrains.kotlin.com.intellij.openapi.util.Key
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.read
import kotlin.concurrent.write

private class AnalysisProjectState {
  val lock = ReentrantReadWriteLock(true)
  @Volatile var failure: Throwable? = null

  fun checkAvailable() {
    failure?.let { throw IllegalStateException("Analysis environment has failed", it) }
  }
}

private val analysisStateKey = Key.create<AnalysisProjectState>("acs.kotlin.analysis.project.state")

internal fun Project.installAnalysisProjectLock() {
  putUserData(analysisStateKey, AnalysisProjectState())
}

internal val Project.analysisFailure: Throwable?
  get() = checkNotNull(getUserData(analysisStateKey)).failure

internal fun Project.invalidateAnalysis(failure: Throwable) {
  val state = checkNotNull(getUserData(analysisStateKey))
  state.lock.write {
    if (state.failure == null) state.failure = failure
  }
}

internal fun <T> Project.analysisRead(action: () -> T): T {
  val state = checkNotNull(getUserData(analysisStateKey))
  return state.lock.read {
    state.checkAvailable()
    action().also { state.checkAvailable() }
  }
}

internal fun <T> Project.analysisWrite(action: () -> T): T {
  val state = checkNotNull(getUserData(analysisStateKey))
  return state.lock.write {
    state.checkAvailable()
    action().also { state.checkAvailable() }
  }
}

internal fun <T> Project.analysisMutation(action: () -> T): T {
  val state = checkNotNull(getUserData(analysisStateKey))
  return state.lock.write {
    state.checkAvailable()
    try {
      action().also { state.checkAvailable() }
    } catch (failure: Throwable) {
      if (state.failure == null) state.failure = failure
      throw failure
    }
  }
}

internal fun <T> Project.analysisCleanup(action: () -> T): T {
  val state = checkNotNull(getUserData(analysisStateKey))
  return state.lock.write(action)
}
