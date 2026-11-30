package com.tom.rv2ide.language.services.kotlin.backend.analysis.registrar

import com.tom.rv2ide.language.services.kotlin.backend.analysis.live.LiveSourceFileRegistry
import com.tom.rv2ide.language.services.kotlin.backend.analysis.source.LiveJavaFileManager
import java.nio.file.Files
import java.nio.file.Path
import org.jetbrains.kotlin.com.intellij.ide.highlighter.JavaFileType
import org.jetbrains.kotlin.com.intellij.openapi.progress.ProgressManager
import org.jetbrains.kotlin.com.intellij.openapi.project.Project
import org.jetbrains.kotlin.com.intellij.openapi.roots.ProjectFileIndex
import org.jetbrains.kotlin.com.intellij.openapi.vfs.StandardFileSystems
import org.jetbrains.kotlin.com.intellij.openapi.vfs.VirtualFile
import org.jetbrains.kotlin.com.intellij.psi.impl.file.impl.JavaFileManager
import org.jetbrains.kotlin.com.intellij.psi.impl.search.JavaNullMethodArgumentIndex
import org.jetbrains.kotlin.com.intellij.psi.impl.search.JavaNullMethodArgumentIndex.MethodCallData
import org.jetbrains.kotlin.com.intellij.psi.search.GlobalSearchScope
import org.jetbrains.kotlin.com.intellij.util.Processor
import org.jetbrains.kotlin.com.intellij.util.indexing.FileContentImpl
import org.jetbrains.kotlin.com.intellij.util.indexing.IndexingDataKeys

internal class LiveJavaNullArgumentIndex(
    private val project: Project,
    private val files: LiveProjectFiles,
    private val registry: LiveSourceFileRegistry,
) : AutoCloseable {
  private class Table(val revision: Long) {
    val byFile = HashMap<Path, Set<MethodCallData>>()
    val byKey = HashMap<MethodCallData, MutableSet<Path>>()

    fun replace(path: Path, keys: Set<MethodCallData>) {
      byFile.remove(path)?.forEach { key ->
        val paths = byKey.getValue(key)
        paths.remove(path)
        if (paths.isEmpty()) byKey.remove(key)
      }
      if (keys.isEmpty()) return
      byFile[path] = keys
      for (key in keys) byKey.getOrPut(key) { HashSet() }.add(path)
    }
  }

  private val indexer by lazy { JavaNullMethodArgumentIndex().indexer }
  private var table: Table? = null
  private val changed = LinkedHashSet<Path>()

  @Synchronized
  fun sourceChanged(path: Path) {
    if (table != null) changed.add(path.toAbsolutePath().normalize())
  }

  fun process(keys: Set<MethodCallData>, scope: GlobalSearchScope, processor: Processor<in VirtualFile>): Boolean {
    ProgressManager.checkCanceled()
    if (keys.isEmpty()) return true
    for (path in candidates(keys)) {
      ProgressManager.checkCanceled()
      val file = currentFile(path) ?: continue
      if (scope.contains(file) && !processor.process(file)) return false
    }
    return true
  }

  private fun currentFile(path: Path): VirtualFile? = registry.virtualFile(path) ?: if (Files.isRegularFile(path)) {
    requireNotNull(StandardFileSystems.local().findFileByPath(path.toString()))
  } else null

  private fun keys(file: VirtualFile, activePath: Path?): Set<MethodCallData> {
    if (file.isDirectory || file.fileType != JavaFileType.INSTANCE || !ProjectFileIndex.getInstance(project).isInSourceContent(file)) {
      return emptySet()
    }
    val content = if (activePath == null) FileContentImpl.createByFile(file, project) else {
      val manager = JavaFileManager.getInstance(project) as LiveJavaFileManager
      val psi = requireNotNull(manager.currentFile(activePath))
      FileContentImpl.createByText(file, psi.viewProvider.contents, project).apply {
        putUserData(IndexingDataKeys.PSI_FILE, psi)
      }
    }
    return indexer.map(content).keys
  }

  @Synchronized
  private fun candidates(requested: Set<MethodCallData>): List<Path> {
    val revision = files.fileSetRevision
    val previous = table
    val current = if (previous == null || previous.revision != revision) {
      table = null
      changed.clear()
      val fresh = Table(revision)
      files.processProjectJavaSourceFiles(Processor { file ->
        ProgressManager.checkCanceled()
        val activePath = registry.pathForVirtualFile(file)
        val keys = keys(file, activePath)
        if (keys.isNotEmpty()) fresh.replace(activePath ?: Path.of(file.path), keys)
        true
      })
      table = fresh
      fresh
    } else {
      val iterator = changed.iterator()
      while (iterator.hasNext()) {
        ProgressManager.checkCanceled()
        val path = iterator.next()
        val file = currentFile(path)
        previous.replace(path, if (file == null) emptySet() else keys(file, registry.pathForVirtualFile(file)))
        iterator.remove()
      }
      previous
    }
    val smallest = requested.minBy { current.byKey[it]?.size ?: 0 }
    val seed = current.byKey[smallest] ?: return emptyList()
    return seed.filter { path ->
      ProgressManager.checkCanceled()
      requested.size == 1 || current.byFile.getValue(path).containsAll(requested)
    }
  }

  @Synchronized
  override fun close() {
    table = null
    changed.clear()
  }
}
