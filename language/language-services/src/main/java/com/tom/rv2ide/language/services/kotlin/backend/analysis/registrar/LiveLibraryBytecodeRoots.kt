package com.tom.rv2ide.language.services.kotlin.backend.analysis.registrar

import com.tom.rv2ide.progress.ICancelChecker
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileTime
import java.util.zip.ZipFile
import org.jetbrains.kotlin.com.intellij.codeInspection.bytecodeAnalysis.bytecodeOwnerHash
import org.jetbrains.kotlin.com.intellij.openapi.progress.ProgressManager
import org.jetbrains.kotlin.com.intellij.openapi.vfs.StandardFileSystems
import org.jetbrains.kotlin.com.intellij.openapi.vfs.VirtualFile
import org.jetbrains.kotlin.com.intellij.openapi.vfs.impl.jar.CoreJarFileSystem
import org.objectweb.asm.ClassReader

internal class LiveLibraryBytecodeRoots(private val roots: List<Path>) : AutoCloseable {
  private data class Stamp(val directory: Boolean, val modified: FileTime, val size: Long, val key: Any?)
  private class Entry(val hash: Long, val name: String) {
    var file: VirtualFile? = null
  }
  private class AnnotationFiles {
    val byName = HashMap<String, MutableList<Entry>>()
    var indexed = 0
  }
  private class Generation(val stamp: Stamp?, val entries: List<Entry>, val jars: CoreJarFileSystem?) {
    var annotations: AnnotationFiles? = null
  }
  private val generations = HashMap<Path, Generation>()

  @Synchronized
  fun candidates(hash: Long): List<VirtualFile> = buildList {
    for (root in roots) {
      ProgressManager.checkCanceled()
      val generation = generations.getOrPut(root) { scan(root) }
      val entries = generation.entries
      var lo = 0
      var hi = entries.size
      while (lo < hi) {
        val mid = (lo + hi) ushr 1
        if (entries[mid].hash < hash) lo = mid + 1 else hi = mid
      }
      while (lo < entries.size && entries[lo].hash == hash) {
        ProgressManager.checkCanceled()
        add(file(root, generation, entries[lo++]))
      }
    }
  }

  fun processAnnotationFiles(name: String, visit: (VirtualFile) -> Boolean): Boolean {
    val seen = HashSet<String>()
    for (root in roots) {
      ProgressManager.checkCanceled()
      for (candidate in annotationCandidates(root, name)) {
        ProgressManager.checkCanceled()
        if (seen.add(candidate.path) && !visit(candidate)) return false
      }
    }
    return true
  }

  @Synchronized
  private fun annotationCandidates(root: Path, name: String): List<VirtualFile> {
    val generation = generations.getOrPut(root) { scan(root) }
    val index = generation.annotations ?: AnnotationFiles().also { generation.annotations = it }
    if (index.indexed < generation.entries.size) {
      val scanJars = generation.jars?.let { CoreJarFileSystem() }
      try {
        while (index.indexed < generation.entries.size) {
          ProgressManager.checkCanceled()
          val entry = generation.entries[index.indexed]
          val input = locate(root, scanJars, entry)
          for (key in LiveJavaAnnotationStubs.binaryNames(input)) {
            index.byName.getOrPut(key) { ArrayList(1) }.add(entry)
          }
          index.indexed++
        }
      } finally {
        scanJars?.clearHandlersCache()
      }
    }
    return index.byName[name]?.map { entry ->
      ProgressManager.checkCanceled()
      file(root, generation, entry)
    }.orEmpty()
  }

  private fun file(root: Path, generation: Generation, entry: Entry): VirtualFile =
      entry.file ?: locate(root, generation.jars, entry).also { entry.file = it }

  private fun locate(root: Path, jars: CoreJarFileSystem?, entry: Entry): VirtualFile {
    val file = if (jars == null) StandardFileSystems.local().findFileByPath(root.resolve(entry.name).toString())
    else jars.findFileByPath("$root!/${entry.name}")
    return checkNotNull(file) { "Indexed library class is unavailable: $root / ${entry.name}" }
  }

  @Synchronized
  fun changedRoots(cancel: ICancelChecker): List<Path> = generations.mapNotNull { (root, generation) ->
    cancel.abortIfCancelled()
    root.takeIf { stamp(root) != generation.stamp }
  }

  @Synchronized
  fun invalidate(paths: Collection<Path>): Boolean {
    val affected = roots.filter { root -> paths.any { it.startsWith(root) || root.startsWith(it) } }
    for (root in affected) generations.remove(root)?.jars?.clearHandlersCache()
    return affected.isNotEmpty()
  }

  @Synchronized
  override fun close() {
    generations.values.forEach { it.jars?.clearHandlersCache() }
    generations.clear()
  }

  private fun stamp(root: Path): Stamp? = try {
    val attrs = Files.readAttributes(root, BasicFileAttributes::class.java)
    Stamp(attrs.isDirectory, attrs.lastModifiedTime(), attrs.size(), attrs.fileKey())
  } catch (_: NoSuchFileException) {
    null
  }

  private fun scan(root: Path): Generation {
    val stamp = stamp(root) ?: return Generation(null, emptyList(), null)
    val entries = ArrayList<Entry>()
    fun add(name: String) {
      if (!name.endsWith(".class")) return
      val binary = name.removeSuffix(".class")
      val owner = if (binary.startsWith("META-INF/versions/")) {
        binary.removePrefix("META-INF/versions/").substringAfter('/')
      } else binary
      entries.add(Entry(bytecodeOwnerHash(owner), name))
    }
    val jars = when {
      stamp.directory -> {
        Files.walk(root).use { stream ->
          stream.forEach { file ->
            ProgressManager.checkCanceled()
            if (file.fileName.toString().endsWith(".class") && Files.isRegularFile(file)) {
              add(root.relativize(file).toString().replace('\\', '/'))
            }
          }
        }
        null
      }
      root.fileName.toString().endsWith(".class") -> {
        val owner = Files.newInputStream(root).use { ClassReader(it).className }
        entries.add(Entry(bytecodeOwnerHash(owner), ""))
        null
      }
      else -> {
        ZipFile(root.toFile()).use { zip ->
          val iterator = zip.entries()
          while (iterator.hasMoreElements()) {
            ProgressManager.checkCanceled()
            val entry = iterator.nextElement()
            if (!entry.isDirectory) add(entry.name)
          }
        }
        CoreJarFileSystem()
      }
    }
    entries.sortWith { left, right -> left.hash.compareTo(right.hash) }
    return Generation(stamp, entries, jars)
  }
}