package com.tom.rv2ide.language.services.kotlin.backend.analysis.registrar

import com.tom.rv2ide.common.logging.IdeLogConfig
import com.tom.rv2ide.language.services.kotlin.logging.KlsLogs
import org.jetbrains.kotlin.com.intellij.ide.highlighter.JavaFileType
import org.jetbrains.kotlin.com.intellij.openapi.progress.ProgressManager
import org.jetbrains.kotlin.com.intellij.openapi.project.Project
import org.jetbrains.kotlin.com.intellij.openapi.util.ModificationTracker
import org.jetbrains.kotlin.com.intellij.openapi.vfs.VirtualFile
import org.jetbrains.kotlin.com.intellij.psi.PsiClass
import org.jetbrains.kotlin.com.intellij.psi.PsiElement
import org.jetbrains.kotlin.com.intellij.psi.PsiJavaFile
import org.jetbrains.kotlin.com.intellij.psi.PsiMethod
import org.jetbrains.kotlin.com.intellij.psi.PsiRecursiveElementWalkingVisitor
import org.jetbrains.kotlin.com.intellij.psi.PsiManager
import org.jetbrains.kotlin.com.intellij.psi.impl.java.stubs.index.JavaStubIndexKeys
import org.jetbrains.kotlin.com.intellij.psi.search.GlobalSearchScope
import org.jetbrains.kotlin.com.intellij.psi.stubs.StubIndex
import org.jetbrains.kotlin.com.intellij.psi.stubs.StubIndexKey
import org.jetbrains.kotlin.com.intellij.util.Processor
import org.jetbrains.kotlin.com.intellij.util.indexing.IdFilter
import org.jetbrains.kotlin.com.intellij.psi.tree.IFileElementType
import java.util.concurrent.ConcurrentHashMap

internal class LiveStubIndex : StubIndex() {
  private val projects = ConcurrentHashMap<Project, LiveProjectFiles>()

  fun bind(project: Project, files: LiveProjectFiles) {
    check(projects.putIfAbsent(project, files) == null) { "Analysis project stub index already registered" }
  }

  fun unbind(project: Project) {
    projects.remove(project)
  }

  private fun files(project: Project): LiveProjectFiles =
      checkNotNull(projects[project]) { "Analysis project stub index is not registered" }

  private class QuerySummary {
    var queries = 0
    var totalNs = 0L
    var maxNs = 0L
    var failed = 0
  }

  private val querySummary = ThreadLocal<QuerySummary>()

  fun <T> withQuerySummary(file: java.nio.file.Path, version: Int, revision: Long, action: () -> T): T {
    if (!IdeLogConfig.shouldLogInfo()) return action()
    val previous = querySummary.get()
    val summary = QuerySummary()
    querySummary.set(summary)
    var completed = false
    try {
      return action().also { completed = true }
    } finally {
      if (previous == null) querySummary.remove() else querySummary.set(previous)
      KlsLogs.info(
          "Java StubIndex round perf: file={}, version={}, revision={}, queries={}, totalQueryUs={}, maxQueryUs={}, failed={}, completed={}",
          file, version, revision, summary.queries, summary.totalNs / 1_000L,
          summary.maxNs / 1_000L, summary.failed, completed,
      )
    }
  }

  private inline fun <T> traceQuery(action: () -> T): T {
    val summary = querySummary.get() ?: return action()
    val startedAt = System.nanoTime()
    var completed = false
    try {
      return action().also { completed = true }
    } finally {
      val totalNs = System.nanoTime() - startedAt
      summary.queries++
      summary.totalNs += totalNs
      summary.maxNs = maxOf(summary.maxNs, totalNs)
      if (!completed) summary.failed++
    }
  }

  private fun requireSupported(indexKey: StubIndexKey<*, *>) {
    if (indexKey !== JavaStubIndexKeys.METHODS && indexKey !== JavaStubIndexKeys.CLASS_SHORT_NAMES) {
      throw UnsupportedOperationException("Analysis stub index is not implemented: $indexKey")
    }
  }

  private fun classes(project: Project): LiveJavaDirectInheritorsIndex =
      checkNotNull(project.getService(LiveJavaDirectInheritorsIndex::class.java))

  override fun <Key, Psi : PsiElement> processElements(
      indexKey: StubIndexKey<Key, Psi>,
      key: Key,
      project: Project,
      scope: GlobalSearchScope?,
      idFilter: IdFilter?,
      requiredClass: Class<Psi>,
      processor: Processor<in Psi>,
  ): Boolean = traceQuery {
    processElementsInScope(indexKey, key, project, scope, idFilter, requiredClass, processor)
  }

  private fun <Key, Psi : PsiElement> processElementsInScope(
      indexKey: StubIndexKey<Key, Psi>, key: Key, project: Project, scope: GlobalSearchScope?,
      idFilter: IdFilter?, requiredClass: Class<Psi>, processor: Processor<in Psi>,
  ): Boolean {
    if (idFilter != null) {
      throw UnsupportedOperationException("Analysis stub index does not support IdFilter")
    }
    if (indexKey === JavaStubIndexKeys.ANNOTATIONS) {
      val index = project.getService(LiveJavaAnnotationIndex::class.java)
      return index.process(key as String, scope, Processor { annotation ->
        !requiredClass.isInstance(annotation) || processor.process(requiredClass.cast(annotation))
      })
    }
    requireSupported(indexKey)
    val methodName = key as? String ?: return true
    if (indexKey === JavaStubIndexKeys.CLASS_SHORT_NAMES) {
      val index = classes(project)
      val cache = HashMap<VirtualFile, List<PsiClass>>()
      for (candidate in index.classesByName(methodName)) {
        ProgressManager.checkCanceled()
        if (scope != null && !scope.contains(candidate.file)) continue
        val element = index.materialize(candidate, cache)
        if (requiredClass.isInstance(element) && !processor.process(requiredClass.cast(element))) return false
      }
      return true
    }
    val psiManager = PsiManager.getInstance(project)
    return files(project).process(scope, null, Processor { virtualFile ->
      ProgressManager.checkCanceled()
      if (virtualFile.isDirectory || virtualFile.fileType != JavaFileType.INSTANCE) return@Processor true
      val psiFile = psiManager.findFile(virtualFile) as? PsiJavaFile ?: return@Processor true
      var completed = true
      psiFile.accept(object : PsiRecursiveElementWalkingVisitor() {
        override fun visitElement(element: PsiElement) {
          if (!completed) return
          ProgressManager.checkCanceled()
          if (element is PsiMethod && element.name == methodName && requiredClass.isInstance(element)) {
            @Suppress("UNCHECKED_CAST")
            completed = processor.process(element as Psi)
            if (!completed) return
          }
          super.visitElement(element)
        }
      })
      completed
    })
  }

  override fun <Key> getAllKeys(indexKey: StubIndexKey<Key, *>, project: Project): Collection<Key> {
    val result = LinkedHashSet<Key>()
    processAllKeys(indexKey, Processor { result.add(it); true }, GlobalSearchScope.allScope(project), null)
    return result
  }

  override fun <Key> processAllKeys(
      indexKey: StubIndexKey<Key, *>,
      processor: Processor<in Key>,
      scope: GlobalSearchScope,
      idFilter: IdFilter?,
  ): Boolean {
    requireSupported(indexKey)
    if (idFilter != null) {
      throw UnsupportedOperationException("Analysis stub index does not support IdFilter")
    }
    val project = requireNotNull(scope.project)
    if (indexKey === JavaStubIndexKeys.CLASS_SHORT_NAMES) {
      for (name in classes(project).classNames(scope)) {
        ProgressManager.checkCanceled()
        @Suppress("UNCHECKED_CAST")
        if (!processor.process(name as Key)) return false
      }
      return true
    }
    val seen = HashSet<String>()
    val psiManager = PsiManager.getInstance(project)
    return files(project).process(scope, null, Processor { virtualFile ->
      ProgressManager.checkCanceled()
      if (virtualFile.isDirectory || virtualFile.fileType != JavaFileType.INSTANCE) return@Processor true
      val psiFile = psiManager.findFile(virtualFile) as? PsiJavaFile ?: return@Processor true
      var completed = true
      psiFile.accept(object : PsiRecursiveElementWalkingVisitor() {
        override fun visitElement(element: PsiElement) {
          if (!completed) return
          ProgressManager.checkCanceled()
          if (element is PsiMethod && seen.add(element.name)) {
            @Suppress("UNCHECKED_CAST")
            completed = processor.process(element.name as Key)
            if (!completed) return
          }
          super.visitElement(element)
        }
      })
      completed
    })
  }

  override fun <Key> getContainingFilesIterator(
      indexKey: StubIndexKey<Key, *>,
      dataKey: Key,
      project: Project,
      scope: GlobalSearchScope,
  ): Iterator<VirtualFile> = traceQuery {
    containingFiles(indexKey, dataKey, project, scope)
  }

  private fun <Key> containingFiles(
      indexKey: StubIndexKey<Key, *>, dataKey: Key, project: Project, scope: GlobalSearchScope,
  ): Iterator<VirtualFile> {
    requireSupported(indexKey)
    val methodName = dataKey as? String ?: return emptyList<VirtualFile>().iterator()
    if (indexKey === JavaStubIndexKeys.CLASS_SHORT_NAMES) {
      return classes(project).classesByName(methodName).asSequence()
          .map { it.file }.filter { scope.contains(it) }.distinct().toList().iterator()
    }
    val result = ArrayList<VirtualFile>()
    val psiManager = PsiManager.getInstance(project)
    files(project).process(scope, null, Processor { virtualFile ->
      ProgressManager.checkCanceled()
      if (virtualFile.isDirectory || virtualFile.fileType != JavaFileType.INSTANCE) return@Processor true
      val psiFile = psiManager.findFile(virtualFile) as? PsiJavaFile ?: return@Processor true
      var found = false
      psiFile.accept(object : PsiRecursiveElementWalkingVisitor() {
        override fun visitElement(element: PsiElement) {
          if (found) return
          ProgressManager.checkCanceled()
          if (element is PsiMethod && element.name == methodName) {
            found = true
            return
          }
          super.visitElement(element)
        }
      })
      if (found) result += virtualFile
      true
    })
    return result.iterator()
  }

  override fun <Key> getMaxContainingFileCount(
      indexKey: StubIndexKey<Key, *>,
      dataKey: Key,
      project: Project,
      scope: GlobalSearchScope,
  ): Int {
    requireSupported(indexKey)
    return Int.MAX_VALUE
  }

  override fun forceRebuild(e: Throwable) {
    projects.values.forEach { it.invalidate() }
  }

  override fun getPerFileElementTypeModificationTracker(fileElementType: IFileElementType): ModificationTracker =
      ModificationTracker { projects.values.sumOf { it.modificationStamp } }

  override fun getStubIndexModificationTracker(project: Project): ModificationTracker =
      ModificationTracker { files(project).modificationStamp }
}
