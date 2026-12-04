package com.tom.rv2ide.language.services.kotlin.backend.analysis.source

import com.github.javaparser.StaticJavaParser
import com.github.javaparser.ast.body.AnnotationDeclaration
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration
import com.github.javaparser.ast.body.EnumDeclaration
import com.tom.rv2ide.language.services.kotlin.backend.analysis.binary.JvmClassEntry
import com.tom.rv2ide.language.services.kotlin.backend.analysis.binary.JvmClassKind
import com.tom.rv2ide.language.services.kotlin.logging.KlsLogs
import com.tom.rv2ide.projects.models.ActiveDocumentSnapshot
import java.nio.charset.Charset
import java.nio.file.Files
import java.nio.file.Path

internal class JavaSourceIndex(
    private val rootsForModule: (String) -> List<Path>,
) : AutoCloseable {

  private class ModuleTable(
      val byPackage: Map<String, List<JvmClassEntry>>,
      val byName: List<JvmClassEntry>,
      val files: List<Path>,
      val entriesByFile: Map<Path, List<JvmClassEntry>>,
  )

  private val tables = HashMap<String, ModuleTable?>()
  private val locks = HashMap<String, Any>()
  private val overlays = HashMap<Path, List<JvmClassEntry>>()

  // Guarded by [tables]. Incremented whenever a build that started earlier may have read stale
  // inputs, so its result must not be published.
  private var generation = 0L

  fun invalidate() {
    synchronized(tables) {
      generation++
      tables.clear()
    }
  }

  class Update internal constructor(
      internal val path: Path,
      internal val entries: List<JvmClassEntry>?,
      internal val overlay: Boolean,
  )

  fun prepareDocument(snapshot: ActiveDocumentSnapshot): Update =
      Update(snapshot.file.normalize(), parseEntries(snapshot.content), overlay = true)

  fun prepareClose(path: Path): Update {
    val normalized = path.normalize()
    return Update(normalized, readDiskEntries(normalized), overlay = false)
  }

  fun publishDocument(snapshot: ActiveDocumentSnapshot) = publish(prepareDocument(snapshot))

  fun publish(update: Update) {
    synchronized(tables) {
      val path = update.path
      if (update.overlay) {
        val entries = update.entries ?: overlays[path]
            ?: tables.values.firstNotNullOfOrNull { it?.entriesByFile?.get(path) }
            ?: emptyList()
        overlays[path] = entries
        publishFile(path, entries)
      } else {
        overlays.remove(path)
        val entries = update.entries
        if (entries != null) publishFile(path, entries)
        else tables.entries.removeAll { it.value?.entriesByFile?.containsKey(path) == true }
      }
      generation++
    }
  }

  fun removeUnder(root: Path) {
    val normalized = root.normalize()
    synchronized(tables) {
      overlays.keys.removeAll { it == normalized || it.startsWith(normalized) }
      generation++
      tables.clear()
    }
  }

  private fun publishFile(path: Path, entries: List<JvmClassEntry>) {
    tables.entries.forEach { module ->
      val table = module.value ?: return@forEach
      if (path !in table.entriesByFile || table.entriesByFile[path] == entries) return@forEach
      val entriesByFile = LinkedHashMap(table.entriesByFile)
      entriesByFile[path] = entries
      module.setValue(assembleTable(entriesByFile, table.files))
    }
  }

  fun classesInPackage(modulePath: String?, packageName: String): List<JvmClassEntry> {
    val table = tableFor(modulePath) ?: return emptyList()
    return table.byPackage[packageName].orEmpty()
  }

  /**
   * Returns the Java source files visited while building the type table for [modulePath].
   *
   * The table is built on first use for a module, so a cold call walks the module roots like any
   * other query. Callers only get paths: document contents (active or disk) and reference
   * resolution stay their responsibility.
   */
  fun sourceFiles(modulePath: String?): List<Path> {
    val table = tableFor(modulePath) ?: return emptyList()
    return table.files
  }

  fun classesBySimpleNamePrefix(
      modulePath: String?,
      prefix: String,
      limit: Int,
  ): List<JvmClassEntry> {
    if (limit <= 0) return emptyList()
    val table = tableFor(modulePath) ?: return emptyList()
    val result = ArrayList<JvmClassEntry>(minOf(limit, 16))
    for (entry in table.byName) {
      if (!entry.simpleName.startsWith(prefix, ignoreCase = true)) continue
      result += entry
      if (result.size >= limit) break
    }
    return result
  }

  override fun close() {
    synchronized(tables) {
      generation++
      tables.clear()
      locks.clear()
      overlays.clear()
    }
  }

  private fun tableFor(modulePath: String?): ModuleTable? {
    if (modulePath == null) return null
    synchronized(tables) {
      if (tables.containsKey(modulePath)) return tables[modulePath]
    }
    val lock = synchronized(tables) { locks.getOrPut(modulePath) { Any() } }
    synchronized(lock) {
      val generationAtBuild =
          synchronized(tables) {
            if (tables.containsKey(modulePath)) return tables[modulePath]
            generation
          }
      val built =
          runCatching { buildTable(modulePath) }.onFailure {
            KlsLogs.warn("Java source index: unable to index module {}", modulePath, it)
          }.getOrNull()
      synchronized(tables) {
        if (generation != generationAtBuild) return null
        tables[modulePath] = built
      }
      return built
    }
  }

  private fun buildTable(modulePath: String): ModuleTable {
    val roots = rootsForModule(modulePath)
    val started = System.nanoTime()
    val files = LinkedHashSet<Path>()
    for (root in roots) {
      if (!Files.isDirectory(root)) continue
      runCatching {
            Files.walk(root).use { stream ->
              stream.iterator().asSequence()
                  .filter { Files.isRegularFile(it) && it.toString().endsWith(".java") }
                  .forEach { files.add(it.normalize()) }
            }
          }
          .onFailure {
            KlsLogs.warn("Java source index: unable to walk root {}", root, it)
          }
    }
    val entriesByFile = LinkedHashMap<Path, List<JvmClassEntry>>()
    for (file in files) {
      val overlay = synchronized(tables) { overlays[file] }
      entriesByFile[file] = overlay ?: readDiskEntries(file).orEmpty()
    }
    val table = assembleTable(entriesByFile, files.toList())
    KlsLogs.info(
        "Java source index: module={}, roots={}, classes={}, durationMs={}",
        modulePath,
        roots.size,
        table.byName.size,
        (System.nanoTime() - started) / 1_000_000,
    )
    return table
  }

  private fun readDiskEntries(file: Path): List<JvmClassEntry>? {
    val text = runCatching {
      Files.newBufferedReader(file, Charset.defaultCharset()).use { it.readText() }
    }.getOrNull() ?: return null
    return parseEntries(text)
  }

  private fun parseEntries(text: String): List<JvmClassEntry>? {
    val unit = runCatching { StaticJavaParser.parse(text) }.getOrNull() ?: return null
    val packageName = unit.packageDeclaration.map { it.nameAsString }.orElse("")
    return unit.types.mapNotNull { type ->
      if (!type.isPublic) return@mapNotNull null
      val kind =
          when (type) {
            is ClassOrInterfaceDeclaration ->
                if (type.isInterface) JvmClassKind.INTERFACE else JvmClassKind.CLASS
            is EnumDeclaration -> JvmClassKind.ENUM
            is AnnotationDeclaration -> JvmClassKind.ANNOTATION
            else -> JvmClassKind.CLASS
          }
      JvmClassEntry(packageName, type.nameAsString, kind)
    }
  }

  private fun assembleTable(
      entriesByFile: Map<Path, List<JvmClassEntry>>,
      files: List<Path>,
  ): ModuleTable {
    val entries = LinkedHashSet<JvmClassEntry>()
    entriesByFile.values.forEach { entries.addAll(it) }
    val byName =
        entries.sortedWith(
            compareBy<JvmClassEntry, String>(String.CASE_INSENSITIVE_ORDER) { it.simpleName }
                .thenBy { it.packageName }
        )
    return ModuleTable(entries.groupBy { it.packageName }, byName, files, entriesByFile)
  }
}