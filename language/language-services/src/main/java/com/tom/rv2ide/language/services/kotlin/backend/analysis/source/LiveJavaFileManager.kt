package com.tom.rv2ide.language.services.kotlin.backend.analysis.source

import com.tom.rv2ide.common.logging.IdeLogConfig
import com.tom.rv2ide.language.services.kotlin.logging.KlsLogs
import com.tom.rv2ide.language.services.kotlin.backend.analysis.environment.analysisCleanup
import com.tom.rv2ide.language.services.kotlin.backend.analysis.environment.analysisRead
import com.tom.rv2ide.language.services.kotlin.backend.analysis.environment.analysisMutation
import com.tom.rv2ide.language.services.kotlin.backend.analysis.live.LiveSourceFileRegistry
import com.tom.rv2ide.language.services.kotlin.backend.analysis.registrar.LiveJavaNullArgumentIndex
import com.tom.rv2ide.language.services.kotlin.backend.analysis.scheduler.AnalysisApiGuard
import com.tom.rv2ide.language.services.kotlin.backend.analysis.services.LiveJavaDocumentCommitProcessor.CommitOutcome
import com.tom.rv2ide.language.services.kotlin.backend.analysis.services.LiveJavaFileDocumentManager
import com.tom.rv2ide.language.services.kotlin.backend.analysis.services.LiveDiagnosticLocalization
import org.jetbrains.kotlin.com.intellij.l10n.LocalizationStateService
import com.tom.rv2ide.progress.ICancelChecker
import com.tom.rv2ide.projects.FileManager
import com.tom.rv2ide.projects.models.ActiveDocumentSnapshot
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionStage
import org.jetbrains.kotlin.com.intellij.openapi.fileEditor.FileDocumentManager
import org.jetbrains.kotlin.com.intellij.util.concurrency.ThreadingAssertions
import com.tom.rv2ide.language.services.kotlin.backend.analysis.live.createLiveSourcePsiFile
import org.jetbrains.kotlin.analysis.api.platform.modification.KotlinModuleOutOfBlockModificationEvent
import org.jetbrains.kotlin.analysis.api.platform.modification.publishModificationEvent
import org.jetbrains.kotlin.com.intellij.ide.highlighter.JavaFileType
import org.jetbrains.kotlin.com.intellij.lang.java.JavaLanguage
import org.jetbrains.kotlin.com.intellij.psi.impl.PsiModificationTrackerImpl
import org.jetbrains.kotlin.com.intellij.psi.impl.PsiManagerImpl
import org.jetbrains.kotlin.com.intellij.psi.impl.file.impl.FileManagerImpl
import org.jetbrains.kotlin.com.intellij.openapi.application.ApplicationManager
import org.jetbrains.kotlin.com.intellij.openapi.fileEditor.impl.LoadTextUtil
import org.jetbrains.kotlin.com.intellij.openapi.project.Project
import org.jetbrains.kotlin.com.intellij.openapi.vfs.VirtualFile
import org.jetbrains.kotlin.com.intellij.openapi.vfs.VirtualFileManager
import org.jetbrains.kotlin.com.intellij.openapi.module.Module
import org.jetbrains.kotlin.com.intellij.psi.PsiFile
import org.jetbrains.kotlin.com.intellij.openapi.util.Computable
import org.jetbrains.kotlin.com.intellij.openapi.util.Key
import org.jetbrains.kotlin.com.intellij.openapi.util.text.StringUtil
import org.jetbrains.kotlin.com.intellij.psi.AbstractFileViewProvider
import org.jetbrains.kotlin.com.intellij.psi.impl.PsiToDocumentSynchronizer
import org.jetbrains.kotlin.com.intellij.psi.PsiClass
import org.jetbrains.kotlin.com.intellij.psi.PsiJavaFile
import org.jetbrains.kotlin.com.intellij.psi.PsiDocumentManager
import org.jetbrains.kotlin.com.intellij.psi.impl.PsiDocumentManagerBase
import org.jetbrains.kotlin.com.intellij.psi.PsiManager
import org.jetbrains.kotlin.com.intellij.psi.PsiPackage
import org.jetbrains.kotlin.com.intellij.psi.impl.file.PsiPackageImpl
import org.jetbrains.kotlin.com.intellij.psi.util.PsiModificationTracker
import org.jetbrains.kotlin.com.intellij.psi.search.GlobalSearchScope
import org.jetbrains.kotlin.load.java.JavaClassFinder
import org.jetbrains.kotlin.load.java.structure.JavaClass
import org.jetbrains.kotlin.load.java.structure.impl.JavaClassImpl
import org.jetbrains.kotlin.load.java.structure.impl.source.JavaElementSourceFactory
import org.jetbrains.kotlin.name.FqName
import org.jetbrains.kotlin.resolve.jvm.KotlinCliJavaFileManager
import java.nio.file.Files
import java.nio.file.Path
import java.util.function.Predicate
private val liveJavaFileInvalidKey = Key.create<Boolean>("acs.kotlin.live.java.file.invalid")

internal fun invalidateJavaPsiCaches(project: Project) {
  val tracker = PsiModificationTracker.getInstance(project) as PsiModificationTrackerImpl
  tracker.incLanguageModificationCount(JavaLanguage.INSTANCE)
  PsiManager.getInstance(project).dropResolveCaches()
  tracker.incCounter()
}

@OptIn(org.jetbrains.kotlin.analysis.api.KaExperimentalApi::class, org.jetbrains.kotlin.analysis.api.KaPlatformInterface::class)
internal class LiveJavaFileManager(
    private val project: Project,
    private val registry: LiveSourceFileRegistry,
    private val delegate: KotlinCliJavaFileManager,
    private val sourceIndex: JavaSourceIndex,
    private val onChanged: () -> Unit,
) : KotlinCliJavaFileManager by delegate, AutoCloseable {
  private class OverlaySession(
      val commit: LiveJavaFileDocumentManager.CommitSession,
      val revisions: LiveJavaFileDocumentManager.RevisionSession,
  )

  private class Entry(
      var version: Int,
      var revision: Long,
      val file: PsiJavaFile,
      val diskClassNames: Set<String>,
      var session: OverlaySession? = null,
      var ready: Boolean = true,
      var reparseForLocale: Boolean = false,
      var indexedClasses: List<Pair<String, PsiClass>> = emptyList(),
  )

  private val nullArguments = project.getService(LiveJavaNullArgumentIndex::class.java)
  private val files = LinkedHashMap<Path, Entry>()
  private val classes = HashMap<String, MutableList<PsiClass>>()
  private var closed = false
  private val localization = ApplicationManager.getApplication().getService(LocalizationStateService::class.java)
      as LiveDiagnosticLocalization

  init {
    localization.attach(this)
  }

  fun localeChanged() {
    ThreadingAssertions.assertEventDispatchThread()
    write {
      check(!closed)
      files.values.forEach { entry ->
        if (entry.ready) {
          index(entry, add = false)
          (entry.file.viewProvider as AbstractFileViewProvider).onContentReload()
          index(entry, add = true)
        } else {
          entry.reparseForLocale = true
        }
      }
      invalidateJavaPsiCaches(project)
      files.keys.mapNotNull(registry::moduleForPath).distinct().forEach { module ->
        project.publishModificationEvent(KotlinModuleOutOfBlockModificationEvent(module))
      }
      onChanged()
    }
  }

  fun interface Publication {
    fun publish()
  }

  fun onJavaChange(
      path: Path,
      snapshot: ActiveDocumentSnapshot,
      sourceUpdate: JavaSourceIndex.Update,
      saved: Boolean,
  ): CompletionStage<Publication> {
    ThreadingAssertions.assertEventDispatchThread()
    val normalized = path.normalize()
    require(normalized.toString().endsWith(".java"))
    require(snapshot.file.normalize() == normalized)
    require(sourceUpdate.path == normalized && sourceUpdate.overlay)
    val update = write {
      check(!closed)
      if (registry.moduleForPath(normalized) == null) return@write null
      val previous = files[normalized]
      val current = if (previous != null &&
          (previous.session != null || previous.version == snapshot.version && previous.revision == snapshot.revision)) {
        previous
      } else {
        val file = createLiveSourcePsiFile(
            project, normalized, JavaFileType.INSTANCE, snapshot.content, snapshot.revision,
        ) as PsiJavaFile
        val diskNames = previous?.diskClassNames ?: diskClassNames(normalized)
        previous?.let {
          it.file.putUserData(liveJavaFileInvalidKey, true)
          index(it, add = false)
          registry.unregister(normalized)
        }
        Entry(snapshot.version, snapshot.revision, file, diskNames).also {
          files[normalized] = it
          registry.register(normalized, file.viewProvider.virtualFile)
        }
      }
      if (current.session == null) {
        val psiFiles = (PsiManager.getInstance(project) as PsiManagerImpl).fileManager as FileManagerImpl
        psiFiles.setViewProvider(current.file.viewProvider.virtualFile, current.file.viewProvider)
        val documents = FileDocumentManager.getInstance() as LiveJavaFileDocumentManager
        val commit = documents.openCommitSession(current.file)
        current.session = OverlaySession(commit, commit.openRevisionSession(current.revision))
      }
      check(current.ready) { "Java overlay already has an unfinished revision" }
      val changed = previous !== current || current.version != snapshot.version || current.revision != snapshot.revision
      current.ready = false
      if (changed) index(current, add = false)
      current to changed
    } ?: return CompletableFuture.completedFuture(Publication {
      write {
        check(!closed)
        sourceIndex.publish(sourceUpdate)
      }
    })
    val (entry, changed) = update
    return checkNotNull(entry.session).revisions.apply(snapshot.revision, snapshot.content).thenApply { outcome ->
      check(outcome == CommitOutcome.COMMITTED) { "Java overlay revision was superseded before publication" }
      Publication {
        write {
          check(!closed && files[normalized] === entry && !entry.ready) { "Java overlay was released before publication" }
          val documents = FileDocumentManager.getInstance() as LiveJavaFileDocumentManager
          val provider = entry.file.viewProvider
          val document = checkNotNull(documents.getCachedDocument(provider.virtualFile))
          val manager = PsiDocumentManager.getInstance(project) as PsiDocumentManagerBase
          val trace = IdeLogConfig.shouldLogInfo()
          val startedAt = if (trace) System.nanoTime() else 0L
          val tracker = if (trace) PsiModificationTracker.getInstance(project) else null
          val languageTracker = tracker?.forLanguage(JavaLanguage.INSTANCE)
          val psiBefore = tracker?.modificationCount ?: -1L
          val languageBefore = languageTracker?.modificationCount ?: -1L
          var psiAfterIndex = psiBefore
          var languageAfterIndex = languageBefore
          var verificationNs = 0L
          var sourceIndexNs = 0L
          var classIndexNs = 0L
          var invalidationNs = 0L
          var completed = false
          try {
            check(documents.getManagedFile(project, document) === entry.file)
            check(manager.getCachedViewProviders(document).singleOrNull() === provider)
            check(manager.isCommitted(document) && manager.getEventsSinceCommit(document).isEmpty())
            check(StringUtil.equals(document.immutableCharSequence, snapshot.content))
            check(StringUtil.equals(manager.getLastCommittedText(document), snapshot.content))
            check(StringUtil.equals(provider.contents, snapshot.content))
            check(entry.file.textMatches(snapshot.content))
            if (trace) verificationNs = System.nanoTime() - startedAt
            val sourceStartedAt = if (trace) System.nanoTime() else 0L
            try {
              sourceIndex.publish(sourceUpdate)
            } finally {
              if (trace) sourceIndexNs = System.nanoTime() - sourceStartedAt
            }
            val localeReparsed = entry.reparseForLocale
            if (localeReparsed) {
              index(entry, add = false)
              (provider as AbstractFileViewProvider).onContentReload()
              entry.reparseForLocale = false
            }
            if (changed || localeReparsed) {
              val classStartedAt = if (trace) System.nanoTime() else 0L
              try {
                index(entry, add = true)
              } finally {
                if (trace) classIndexNs = System.nanoTime() - classStartedAt
              }
            }
            if (trace) {
              psiAfterIndex = tracker!!.modificationCount
              languageAfterIndex = languageTracker!!.modificationCount
            }
            val invalidationStartedAt = if (trace) System.nanoTime() else 0L
            try {
              if (changed || localeReparsed) sourceChanged(normalized)
              else if (saved) nullArguments.sourceChanged(normalized)
            } finally {
              if (trace) invalidationNs = System.nanoTime() - invalidationStartedAt
            }
            entry.version = snapshot.version
            entry.revision = snapshot.revision
            entry.ready = true
            completed = true
          } finally {
            if (trace) {
              KlsLogs.info(
                  "Java PSI publish perf: file={}, version={}, revision={}, psi={}, sequence={}, changed={}, saved={}, totalUs={}, verificationUs={}, sourceIndexUs={}, classIndexUs={}, invalidationUs={}, psiBefore={}, psiAfterIndex={}, psiAfterPublish={}, languageBefore={}, languageAfterIndex={}, languageAfterPublish={}, completed={}",
                  normalized, snapshot.version, snapshot.revision, System.identityHashCode(entry.file),
                  (document as org.jetbrains.kotlin.com.intellij.openapi.editor.ex.DocumentEx).modificationSequence,
                  changed, saved, (System.nanoTime() - startedAt) / 1_000L,
                  verificationNs / 1_000L, sourceIndexNs / 1_000L, classIndexNs / 1_000L, invalidationNs / 1_000L,
                  psiBefore, psiAfterIndex, tracker!!.modificationCount,
                  languageBefore, languageAfterIndex, languageTracker!!.modificationCount, completed,
              )
            }
          }
        }
      }
    }
  }

  fun onJavaClose(path: Path, sourceUpdate: JavaSourceIndex.Update): Publication {
    ThreadingAssertions.assertEventDispatchThread()
    val normalized = path.normalize()
    require(sourceUpdate.path == normalized && !sourceUpdate.overlay)
    val previous = write {
      check(!closed)
      val entry = files[normalized] ?: return@write null
      check(entry.ready) { "Java overlay already has an unfinished revision" }
      entry.ready = false
      index(entry, add = false)
      entry.session?.let {
        it.revisions.close()
        it.commit.close()
      }
      entry.session = null
      uncache(entry)
      entry.file.putUserData(liveJavaFileInvalidKey, true)
      entry
    }
    return Publication {
      write {
        check(!closed && files[normalized] === previous) { "Java overlay was replaced before close publication" }
        if (previous != null) reloadDisk(normalized)
        sourceIndex.publish(sourceUpdate)
        if (previous != null) {
          sourceChanged(normalized)
          files.remove(normalized)
          registry.unregister(normalized)
        }
      }
    }
  }

  private fun <T> write(action: () -> T): T = AnalysisApiGuard.withAccess(ICancelChecker.NOOP) {
    ApplicationManager.getApplication().runWriteAction(Computable { project.analysisMutation(action) })
  }

  private fun uncache(entry: Entry) {
    val psiFiles = (PsiManager.getInstance(project) as PsiManagerImpl).fileManager as FileManagerImpl
    psiFiles.setViewProvider(entry.file.viewProvider.virtualFile, null)
  }

  private fun sourceChanged(path: Path) {
    nullArguments.sourceChanged(path)
    invalidateJavaPsiCaches(project)
    registry.moduleForPath(path)?.let { module ->
      project.publishModificationEvent(KotlinModuleOutOfBlockModificationEvent(module))
    }
    onChanged()
  }

  private fun reloadDisk(path: Path) {
    if (!Files.isRegularFile(path)) return
    val diskVirtualFile = requireNotNull(VirtualFileManager.getInstance().findFileByNioPath(path))
    val diskFile = requireNotNull(PsiManager.getInstance(project).findFile(diskVirtualFile))
    val provider = diskFile.viewProvider as AbstractFileViewProvider
    val diskText = LoadTextUtil.loadText(provider.virtualFile)
    val document = requireNotNull(provider.document)
    if (!StringUtil.equals(document.immutableCharSequence, diskText)) {
      PsiToDocumentSynchronizer.performAtomically(diskFile) {
        document.setText(diskText)
      }
    }
    provider.onContentReload()
  }

  fun refresh(path: Path): ActiveDocumentSnapshot? {
    val normalized = path.normalize()
    if (!normalized.toString().endsWith(".java")) return null
    val snapshot = FileManager.getActiveDocumentSnapshot(normalized)
    val previous = read { files[normalized] }
    if (previous?.session != null) return null
    if (snapshot == null && previous == null) return null
    if (snapshot != null && previous?.let { it.version == snapshot.version && it.revision == snapshot.revision } == true) return snapshot
    return write {
      check(!closed)
      val previous = files[normalized]
      if (previous?.session != null) return@write null
      if (snapshot == null && previous == null) return@write null
      if (snapshot != null && previous != null && previous.version == snapshot.version && previous.revision == snapshot.revision) {
        return@write snapshot
      }
      val current = FileManager.getActiveDocumentSnapshot(normalized)
      if (current?.version != snapshot?.version || current?.revision != snapshot?.revision) return@write null
      if (registry.moduleForPath(normalized) == null) return@write null
      val next = snapshot?.let {
        createLiveSourcePsiFile(project, normalized, JavaFileType.INSTANCE, it.content, it.revision) as PsiJavaFile
      }
      val diskNames = previous?.diskClassNames ?: if (next != null) diskClassNames(normalized) else emptySet()
      if (previous != null) {
        previous.file.putUserData(liveJavaFileInvalidKey, true)
        index(previous, add = false)
        files.remove(normalized)
        registry.unregister(normalized)
      }
      if (next != null && snapshot != null) {
        registry.register(normalized, next.viewProvider.virtualFile)
        val entry = Entry(snapshot.version, snapshot.revision, next, diskNames)
        files[normalized] = entry
        index(entry, add = true)
      }
      if (next == null && previous != null) reloadDisk(normalized)
      sourceChanged(normalized)
      snapshot
    }
  }

  private fun diskClassNames(path: Path): Set<String> {
    val virtualFile = VirtualFileManager.getInstance()
        .findFileByNioPath(path) ?: return emptySet()
    val file = PsiManager.getInstance(project).findFile(virtualFile) as? PsiJavaFile ?: return emptySet()
    return file.classes.mapNotNullTo(HashSet()) { it.qualifiedName }
  }

  private fun index(entry: Entry, add: Boolean) {
    if (add) {
      val indexed = ArrayList<Pair<String, PsiClass>>()
      fun visit(klass: PsiClass) {
        klass.qualifiedName?.let { name ->
          classes.getOrPut(name) { ArrayList(1) }.add(klass)
          indexed.add(name to klass)
        }
        klass.innerClasses.forEach(::visit)
      }
      entry.file.classes.forEach(::visit)
      entry.indexedClasses = indexed
    } else {
      entry.indexedClasses.forEach { (name, klass) ->
        classes[name]?.let { values ->
          values.remove(klass)
          if (values.isEmpty()) classes.remove(name)
        }
      }
      entry.indexedClasses = emptyList()
    }
  }

  private fun <T> read(action: () -> T): T =
      ApplicationManager.getApplication().runReadAction(Computable { project.analysisRead(action) })

  /** Returns the active PSI for [path]. Callers must already hold the analysis read lock. */
  fun currentFile(path: Path): PsiJavaFile? = files[path.normalize()]?.takeIf { it.ready }?.file

  fun currentFile(path: Path, version: Int, revision: Long): PsiJavaFile? =
      files[path.normalize()]
          ?.takeIf { it.ready && it.version == version && it.revision == revision }
          ?.file

  fun isAwaitingPublication(path: Path): Boolean = files[path.normalize()]?.ready == false

  fun isShadowed(file: PsiFile): Boolean = read {
    if (file.getUserData(liveJavaFileInvalidKey) == true) return@read true
    val virtualFile = file.viewProvider.virtualFile
    val entry = registry.pathForVirtualFile(virtualFile)?.let(files::get)
    if (entry != null && entry.file === file) {
      !entry.ready
    } else {
      runCatching { files.containsKey(Path.of(virtualFile.path).normalize()) }.getOrDefault(false)
    }
  }

  fun packageFiles(packageName: String, scope: GlobalSearchScope): List<PsiJavaFile> = read {
    files.values.filter { it.ready }.map { it.file }
        .filter { it.packageName == packageName && scope.contains(it.viewProvider.virtualFile) }
  }

  fun subPackageNames(packageName: String, scope: GlobalSearchScope): Set<String> = read {
    val prefix = if (packageName.isEmpty()) "" else "$packageName."
    files.values.asSequence().filter { it.ready }.map { it.file }
        .filter { scope.contains(it.viewProvider.virtualFile) }
        .map { it.packageName }
        .filter { it.startsWith(prefix) && it.length > prefix.length }
        .map { prefix + it.removePrefix(prefix).substringBefore('.') }
        .toSet()
  }

  override fun findClass(qualifiedName: String, scope: GlobalSearchScope): PsiClass? =
      findClasses(qualifiedName, scope).firstOrNull()

  override fun findClasses(qualifiedName: String, scope: GlobalSearchScope): Array<PsiClass> = read {
    val active = classes[qualifiedName].orEmpty()
        .filter { !isShadowed(it.containingFile) && scope.contains(it.containingFile.viewProvider.virtualFile) }
    val disk = delegate.findClasses(qualifiedName, scope).filterNot { isShadowed(it.containingFile) }
    (active + disk).toTypedArray()
  }

  override fun hasClass(qualifiedName: String, scope: GlobalSearchScope, filter: Predicate<PsiClass>): Boolean =
      findClasses(qualifiedName, scope).any { filter.test(it) }

  override fun findClass(request: JavaClassFinder.Request, searchScope: GlobalSearchScope): JavaClass? = read {
    val name = request.classId.asSingleFqName().asString()
    val active = classes[name].orEmpty()
        .firstOrNull { !isShadowed(it.containingFile) && searchScope.contains(it.containingFile.viewProvider.virtualFile) }
    if (active != null) {
      return@read JavaClassImpl(JavaElementSourceFactory.getInstance(project).createPsiSource(active))
    }
    val filteredScope = object : GlobalSearchScope(project) {
      override fun contains(file: VirtualFile): Boolean =
          searchScope.contains(file) &&
              !runCatching { files.containsKey(Path.of(file.path).normalize()) }.getOrDefault(false)

      override fun isSearchInModuleContent(module: Module): Boolean =
          searchScope.isSearchInModuleContent(module)

      override fun isSearchInLibraries(): Boolean = searchScope.isSearchInLibraries()
    }
    delegate.findClass(request, filteredScope)
  }

  override fun findPackage(packageName: String): PsiPackage? = read {
    val active = files.values.any {
      it.ready && it.file.packageName.let { name ->
        name == packageName || packageName.isEmpty() || name.startsWith("$packageName.")
      }
    }
    if (active) PsiPackageImpl(PsiManager.getInstance(project), packageName)
    else delegate.findPackage(packageName)
  }

  override fun knownClassNamesInPackage(packageFqName: FqName): Set<String> = read {
    val allScope = GlobalSearchScope.allScope(project)
    val shadowedNames = files.values.flatMapTo(HashSet()) { it.diskClassNames }
    val names = delegate.knownClassNamesInPackage(packageFqName).orEmpty().filterTo(HashSet()) { name ->
      val qualifiedName = if (packageFqName.isRoot) name else "${packageFqName.asString()}.$name"
      if (qualifiedName !in shadowedNames) {
        true
      } else {
        delegate.findClasses(qualifiedName, allScope).any { !isShadowed(it.containingFile) }
      }
    }
    files.values.forEach { entry ->
      if (entry.ready && entry.file.packageName == packageFqName.asString()) {
        entry.file.classes.mapNotNullTo(names) { it.name }
      }
    }
    names
  }

  fun removeUnder(root: Path) {
    val normalized = root.normalize()
    write {
      val paths = files.keys.filter { it == normalized || it.startsWith(normalized) }
      val modules = paths.mapNotNull(registry::moduleForPath).distinct()
      paths.forEach { path ->
        files.remove(path)?.let {
          it.ready = false
          it.session?.commit?.discard()
          it.session = null
          uncache(it)
          it.file.putUserData(liveJavaFileInvalidKey, true)
          index(it, add = false)
        }
        registry.unregister(path)
        nullArguments.sourceChanged(path)
      }
      if (paths.isNotEmpty()) {
        invalidateJavaPsiCaches(project)
        modules.forEach { project.publishModificationEvent(KotlinModuleOutOfBlockModificationEvent(it)) }
        onChanged()
      }
    }
  }

  override fun close() {
    AnalysisApiGuard.withAccess(ICancelChecker.NOOP) {
      ApplicationManager.getApplication().runWriteAction {
        project.analysisCleanup {
          if (closed) return@analysisCleanup
          closed = true
          localization.detach(this)
          files.values.forEach {
            it.ready = false
            it.session?.commit?.discard()
            it.session = null
            uncache(it)
            it.indexedClasses = emptyList()
            it.file.putUserData(liveJavaFileInvalidKey, true)
          }
          files.keys.forEach(registry::unregister)
          files.clear()
          classes.clear()
          project.messageBus.syncPublisher(PsiModificationTracker.TOPIC).modificationCountChanged()
        }
      }
    }
  }
}
