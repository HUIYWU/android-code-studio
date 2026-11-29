package com.tom.rv2ide.language.services.kotlin.backend.analysis.registrar

import com.tom.rv2ide.language.services.kotlin.backend.analysis.live.LiveSourceFileRegistry
import com.tom.rv2ide.language.services.kotlin.backend.analysis.source.LiveJavaFileManager
import java.nio.file.Files
import java.nio.file.Path
import org.jetbrains.kotlin.com.intellij.ide.highlighter.JavaClassFileType
import org.jetbrains.kotlin.com.intellij.ide.highlighter.JavaFileType
import org.jetbrains.kotlin.com.intellij.openapi.progress.ProgressManager
import org.jetbrains.kotlin.com.intellij.openapi.project.Project
import org.jetbrains.kotlin.com.intellij.openapi.roots.ProjectFileIndex
import org.jetbrains.kotlin.com.intellij.openapi.vfs.StandardFileSystems
import org.jetbrains.kotlin.com.intellij.openapi.vfs.VirtualFile
import org.jetbrains.kotlin.com.intellij.psi.PsiAnnotation
import org.jetbrains.kotlin.com.intellij.psi.PsiManager
import org.jetbrains.kotlin.com.intellij.psi.impl.compiled.ClsFileImpl
import org.jetbrains.kotlin.com.intellij.psi.impl.file.impl.JavaFileManager
import org.jetbrains.kotlin.com.intellij.psi.impl.search.JavaSourceFilterScope
import org.jetbrains.kotlin.com.intellij.psi.impl.source.PsiJavaFileBaseImpl
import org.jetbrains.kotlin.com.intellij.psi.search.GlobalSearchScope
import org.jetbrains.kotlin.com.intellij.psi.search.impl.VirtualFileEnumeration
import org.jetbrains.kotlin.com.intellij.util.Processor

internal class LiveJavaAnnotationIndex(
    private val project: Project,
    private val files: LiveProjectFiles,
    private val registry: LiveSourceFileRegistry,
    private val libraries: LiveLibraryBytecodeRoots,
) : AutoCloseable {
  private class Source(val file: VirtualFile, val names: Set<String>)
  private class Sources(val revision: Long) {
    var mapping = -1L
    var active = emptyMap<Path, VirtualFile>()
    val byPath = HashMap<String, Source>()
    val byName = HashMap<String, MutableSet<VirtualFile>>()

    fun replace(path: String, source: Source?) {
      byPath.remove(path)?.let { old ->
        for (name in old.names) {
          val hits = byName.getValue(name)
          hits.remove(old.file)
          if (hits.isEmpty()) byName.remove(name)
        }
      }
      if (source == null || source.names.isEmpty()) return
      byPath[path] = source
      for (name in source.names) byName.getOrPut(name) { LinkedHashSet() }.add(source.file)
    }
  }
  private var sources: Sources? = null

  private fun sourceFile(file: VirtualFile): PsiJavaFileBaseImpl? {
    val path = registry.pathForVirtualFile(file)
        ?: return PsiManager.getInstance(project).findFile(file) as? PsiJavaFileBaseImpl
    val manager = JavaFileManager.getInstance(project) as LiveJavaFileManager
    return requireNotNull(manager.currentFile(path)) as PsiJavaFileBaseImpl
  }

  fun process(name: String, scope: GlobalSearchScope?, processor: Processor<in PsiAnnotation>): Boolean {
    ProgressManager.checkCanceled()
    val model = ProjectFileIndex.getInstance(project)
    val psi = PsiManager.getInstance(project)
    fun visit(file: VirtualFile): Boolean {
      ProgressManager.checkCanceled()
      if (scope != null && !scope.contains(file)) return true
      val tree = when (file.fileType) {
        JavaFileType.INSTANCE -> {
          if (!files.contains(file) || !(model.isInSourceContent(file) || model.isInLibrarySource(file))) return true
          sourceFile(file)?.calcStubTree() ?: return true
        }
        JavaClassFileType.INSTANCE -> {
          if (!model.isInLibraryClasses(file)) return true
          val compiled = psi.findFile(file) as? ClsFileImpl ?: return true
          compiled.stubTree
        }
        else -> return true
      }
      return LiveJavaAnnotationStubs.process(tree, name, processor)
    }
    var base = scope
    while (base is JavaSourceFilterScope) base = base.delegate
    val explicit = base?.let { VirtualFileEnumeration.extract(it)?.filesIfCollection }
    if (explicit != null) return explicit.all(::visit)
    if (!sourceCandidates(name).all(::visit)) return false
    return scope?.isSearchInLibraries() == false || libraries.processAnnotationFiles(name, ::visit)
  }

  @Synchronized
  private fun sourceCandidates(name: String): List<VirtualFile> {
    val revision = files.fileSetRevision
    val mapping = registry.fileMappingRevision
    val current = sources
    if (current != null && current.revision == revision && current.mapping == mapping) {
      return current.byName[name].orEmpty().toList()
    }
    val active = registry.virtualFilesSnapshot().filterValues { it.fileType == JavaFileType.INSTANCE }
    val model = ProjectFileIndex.getInstance(project)
    fun collect(file: VirtualFile): Source? {
      ProgressManager.checkCanceled()
      if (file.isDirectory || file.fileType != JavaFileType.INSTANCE ||
          !(model.isInSourceContent(file) || model.isInLibrarySource(file))) return null
      val source = sourceFile(file) ?: return null
      return Source(file, LiveJavaAnnotationStubs.sourceNames(source))
    }
    val next = if (current == null || current.revision != revision) {
      Sources(revision).also { fresh ->
        files.processJavaSourceFiles(Processor { file ->
          fresh.replace(files.activePath(file)?.toString() ?: file.path, collect(file))
          true
        })
      }
    } else {
      val changes = HashMap<String, Source?>()
      for (path in current.active.keys + active.keys) {
        ProgressManager.checkCanceled()
        if (current.active[path] === active[path]) continue
        val file = active[path] ?: if (Files.isRegularFile(path)) {
          requireNotNull(StandardFileSystems.local().findFileByPath(path.toString()))
        } else null
        changes[path.toString()] = file?.let(::collect)
      }
      for ((path, source) in changes) current.replace(path, source)
      current
    }
    next.active = active
    next.mapping = mapping
    sources = next
    return next.byName[name].orEmpty().toList()
  }

  @Synchronized
  override fun close() {
    sources = null
  }
}