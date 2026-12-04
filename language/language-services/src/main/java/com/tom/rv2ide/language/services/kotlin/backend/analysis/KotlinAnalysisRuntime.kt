package com.tom.rv2ide.language.services.kotlin.backend.analysis

import com.tom.rv2ide.language.services.kotlin.classpath.KotlinProjectClasspathProvider
import com.tom.rv2ide.language.services.kotlin.semantic.KotlinSemanticRequest
import com.tom.rv2ide.lsp.models.CompletionResult
import com.tom.rv2ide.lsp.models.DefinitionResult
import com.tom.rv2ide.lsp.models.DiagnosticResult
import com.tom.rv2ide.lsp.models.MarkupContent
import com.tom.rv2ide.lsp.models.ReferenceResult
import com.tom.rv2ide.lsp.models.SignatureHelp
import com.tom.rv2ide.projects.models.ActiveDocumentSnapshot
import com.tom.rv2ide.projects.models.OneHopDocumentEdit
import com.tom.rv2ide.progress.ICancelChecker
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionStage

internal data class JavaDocumentEvent(
    val kind: Kind,
    val path: Path,
    val snapshot: ActiveDocumentSnapshot?,
) {
  enum class Kind { OPEN, CHANGE, SAVE, CLOSE }
}

internal interface KotlinAnalysisRuntime {
  fun start(): Boolean
  fun configureIndexingScheduler(schedule: (Path, () -> Unit) -> Unit) = Unit
  fun configureCompletionScheduler(schedule: (() -> Unit) -> Unit) = Unit
  fun onFileOpened(path: Path) = Unit
  fun onFileContentChanged(path: Path, edit: OneHopDocumentEdit? = null) = Unit
  fun onFileClosed(path: Path) = Unit
  fun onFileCreated(path: Path) = Unit
  fun onFileSaved(path: Path) = Unit
  fun onFileRemoved(path: Path) = Unit
  fun onFileMoved(fromPath: Path, toPath: Path) = Unit
  fun onJavaDocumentEvent(event: JavaDocumentEvent, cancelChecker: ICancelChecker): CompletionStage<Unit> {
    cancelChecker.abortIfCancelled()
    when (event.kind) {
      JavaDocumentEvent.Kind.OPEN -> onFileOpened(event.path)
      JavaDocumentEvent.Kind.CHANGE -> onFileContentChanged(event.path)
      JavaDocumentEvent.Kind.SAVE -> onFileSaved(event.path)
      JavaDocumentEvent.Kind.CLOSE -> onFileClosed(event.path)
    }
    return CompletableFuture.completedFuture(Unit)
  }
  fun analyze(
      path: Path,
      snapshot: ActiveDocumentSnapshot?,
      cancelChecker: com.tom.rv2ide.progress.ICancelChecker,
  ): DiagnosticResult?
  fun complete(request: KotlinSemanticRequest): CompletionResult?
  fun hover(request: KotlinSemanticRequest): MarkupContent?
  fun findDefinition(request: KotlinSemanticRequest): DefinitionResult?
  fun findReferences(request: KotlinSemanticRequest): ReferenceResult?
  fun signatureHelp(request: KotlinSemanticRequest): SignatureHelp?
  fun close()
}

internal fun interface KotlinAnalysisRuntimeFactory {
  fun create(
      classpathProvider: KotlinProjectClasspathProvider,
      freshEnvironment: Boolean,
  ): KotlinAnalysisRuntime
}
