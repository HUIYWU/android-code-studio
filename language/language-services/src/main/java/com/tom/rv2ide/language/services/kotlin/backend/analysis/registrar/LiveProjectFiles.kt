package com.tom.rv2ide.language.services.kotlin.backend.analysis.registrar

import com.tom.rv2ide.language.services.kotlin.backend.analysis.KotlinAnalysisProjectContext
import com.tom.rv2ide.language.services.kotlin.backend.analysis.live.LiveSourceFileRegistry
import org.jetbrains.kotlin.com.intellij.ide.highlighter.JavaClassFileType
import org.jetbrains.kotlin.com.intellij.ide.highlighter.JavaFileType
import org.jetbrains.kotlin.com.intellij.openapi.progress.ProgressManager
import org.jetbrains.kotlin.com.intellij.openapi.vfs.StandardFileSystems
import org.jetbrains.kotlin.com.intellij.openapi.vfs.VirtualFile
import org.jetbrains.kotlin.com.intellij.openapi.vfs.local.CoreLocalFileSystem
import org.jetbrains.kotlin.com.intellij.openapi.vfs.local.CoreLocalVirtualFile
import org.jetbrains.kotlin.com.intellij.psi.search.GlobalSearchScope
import org.jetbrains.kotlin.com.intellij.psi.util.JavaImplicitClassUtil
import org.jetbrains.kotlin.com.intellij.util.Processor
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import java.util.concurrent.atomic.AtomicLong
import java.util.zip.ZipFile

// TODO(ACS-ANALYSIS-EXPERIMENT): Validate scopes and archives; JPMS root.findChild still bypasses active module-info.java mappings.
internal class LiveProjectFiles(
    context: KotlinAnalysisProjectContext,
    private val registry: LiveSourceFileRegistry,
) : AutoCloseable {
  internal class ProcessStats(val sampleInterval: Int = 0) {
    var roots: Int = 0
    var snapshotHits: Int = 0
    var snapshotBuilds: Int = 0
    var snapshotBuildUs: Long = 0L
    var entriesSeen: Int = 0
    var duplicateEntries: Int = 0
    var activeOverrides: Int = 0
    var missingVirtualFiles: Int = 0
    var scopeRejected: Int = 0
    var directories: Int = 0
    var javaSources: Int = 0
    var javaClasses: Int = 0
    var otherFiles: Int = 0
    var activeFiles: Int = 0
    var activeScopeRejected: Int = 0
    var processed: Int = 0
    var localEntries: Int = 0
    var archiveEntries: Int = 0
    var localDirectories: Int = 0
    var localJavaSources: Int = 0
    var localJavaClasses: Int = 0
    var localOtherFiles: Int = 0
    var localSamples: Int = 0
    var archiveSamples: Int = 0
    var localVirtualFileNs: Long = 0L
    var archiveVirtualFileNs: Long = 0L
    var classificationSamples: Int = 0
    var classificationNs: Long = 0L
    var scopeSamples: Int = 0
    var scopeNs: Long = 0L
    var processorSamples: Int = 0
    var processorNs: Long = 0L
    var archiveFileHits: Int = 0
    var virtualFileLookups: Int = 0
    var localVirtualFileLookups: Int = 0
    var localVirtualFileHits: Int = 0
    var diskAttributeReads: Int = 0

    fun samples(ordinal: Int): Boolean = sampleInterval > 0 && (ordinal - 1) % sampleInterval == 0

    fun recordFile(file: VirtualFile, local: Boolean, sample: Boolean) {
      val startedAt = if (sample) System.nanoTime() else 0L
      if (file.isDirectory) {
        directories++
        if (local) localDirectories++
      } else {
        when (file.fileType) {
          JavaFileType.INSTANCE -> {
            javaSources++
            if (local) localJavaSources++
          }
          JavaClassFileType.INSTANCE -> {
            javaClasses++
            if (local) localJavaClasses++
          }
          else -> {
            otherFiles++
            if (local) localOtherFiles++
          }
        }
      }
      if (sample) {
        classificationSamples++
        classificationNs += System.nanoTime() - startedAt
      }
    }

    fun add(other: ProcessStats) {
      roots += other.roots
      snapshotHits += other.snapshotHits
      snapshotBuilds += other.snapshotBuilds
      snapshotBuildUs += other.snapshotBuildUs
      entriesSeen += other.entriesSeen
      duplicateEntries += other.duplicateEntries
      activeOverrides += other.activeOverrides
      missingVirtualFiles += other.missingVirtualFiles
      scopeRejected += other.scopeRejected
      directories += other.directories
      javaSources += other.javaSources
      javaClasses += other.javaClasses
      otherFiles += other.otherFiles
      activeFiles += other.activeFiles
      activeScopeRejected += other.activeScopeRejected
      processed += other.processed
      localEntries += other.localEntries
      archiveEntries += other.archiveEntries
      localDirectories += other.localDirectories
      localJavaSources += other.localJavaSources
      localJavaClasses += other.localJavaClasses
      localOtherFiles += other.localOtherFiles
      localSamples += other.localSamples
      archiveSamples += other.archiveSamples
      localVirtualFileNs += other.localVirtualFileNs
      archiveVirtualFileNs += other.archiveVirtualFileNs
      classificationSamples += other.classificationSamples
      classificationNs += other.classificationNs
      scopeSamples += other.scopeSamples
      scopeNs += other.scopeNs
      processorSamples += other.processorSamples
      processorNs += other.processorNs
      archiveFileHits += other.archiveFileHits
      virtualFileLookups += other.virtualFileLookups
      localVirtualFileLookups += other.localVirtualFileLookups
      localVirtualFileHits += other.localVirtualFileHits
      diskAttributeReads += other.diskAttributeReads
    }
  }

  private data class Entry(val path: Path, val archiveEntry: String? = null) {
    @Volatile private var archiveFile: VirtualFile? = null
    @Volatile private var localFile: VirtualFile? = null

    fun virtualFile(stats: ProcessStats?, attributesConsumer: ((BasicFileAttributes) -> Unit)?): VirtualFile? {
      if (archiveEntry == null) {
        stats?.let {
          it.virtualFileLookups++
          it.localVirtualFileLookups++
        }
        if (attributesConsumer != null) {
          val attributes = readAttributes(stats) ?: run {
            localFile = null
            return null
          }
          attributesConsumer(attributes)
          localFile?.let { cached ->
            stats?.let { it.localVirtualFileHits++ }
            return cached
          }
          return CoreLocalVirtualFile(StandardFileSystems.local() as CoreLocalFileSystem, path, attributes)
              .also { localFile = it }
        }
        localFile?.let { cached ->
          if (readAttributes(stats) != null) {
            stats?.let { it.localVirtualFileHits++ }
            return cached
          }
          localFile = null
          return null
        }
        return (StandardFileSystems.local() as CoreLocalFileSystem).findFileByNioFile(path)?.also { localFile = it }
      }
      archiveFile?.let {
        if (stats != null) stats.archiveFileHits++
        return it
      }
      if (stats != null) stats.virtualFileLookups++
      return StandardFileSystems.jar().findFileByPath("$path!/$archiveEntry").also { archiveFile = it }
    }

    private fun readAttributes(stats: ProcessStats?): BasicFileAttributes? {
      if (stats != null) stats.diskAttributeReads++
      return try {
        Files.readAttributes(path, BasicFileAttributes::class.java)
      } catch (_: IOException) {
        null
      }
    }
  }

  private data class Snapshot(
      val byName: Map<String, List<Entry>>,
      val javaByJvmName: Map<String, List<Entry>>,
  )

  private val contentRoots = minimalRoots(context.modules.flatMap { module ->
    listOf(module.projectDirectory) + module.sourceRoots + module.generatedSourceRoots + module.moduleOutputRoots
  })
  private val libraryRoots = context.modules.flatMap { module ->
    module.binaryRoots + module.bootClasspaths + module.libraryAttachments.flatMap { it.binaryPaths + it.sourcePaths }
  }.map { it.toAbsolutePath().normalize() }.distinct()
  private val projectJavaSourceRoots = minimalRoots(context.modules.flatMap { it.sourceRoots })
  private val javaSourceRoots = context.modules.flatMap { module ->
    module.sourceRoots + module.libraryAttachments.flatMap { it.sourcePaths }
  }.map { it.toAbsolutePath().normalize() }.distinct()
  private val snapshots = HashMap<Path, Snapshot>()
  private val revision = AtomicLong()
  private var closed = false

  val fileSetRevision: Long
    get() = revision.get()

  val fileMappingRevision: Long
    get() = registry.fileMappingRevision

  fun activePath(file: VirtualFile): Path? = registry.pathForVirtualFile(file)

  fun containsActiveFile(file: VirtualFile): Boolean = file.isValid && activePath(file)?.let(::belongsToContent) == true

  val modificationStamp: Long
    get() = fileSetRevision + registry.fileMappingRevision

  fun invalidate(path: Path? = null): Int {
    return synchronized(snapshots) {
      val normalized = path?.toAbsolutePath()?.normalize()
      val removedSnapshots = if (normalized == null) {
        val count = snapshots.size
        snapshots.clear()
        count
      } else {
        val removed = snapshots.keys.count { root -> root.startsWith(normalized) || normalized.startsWith(root) }
        snapshots.keys.removeAll { root -> root.startsWith(normalized) || normalized.startsWith(root) }
        removed
      }
      revision.incrementAndGet()
      removedSnapshots
    }
  }

  fun process(
      scope: GlobalSearchScope?,
      names: Set<String>?,
      processor: Processor<in VirtualFile>,
  ): Boolean = process(scope, names, null, null, { file, _ -> processor.process(file) })

  fun processJavaSourceFiles(processor: Processor<in VirtualFile>): Boolean =
      process(null, null, null, null, { file, _ -> processor.process(file) }, javaRoots = javaSourceRoots)

  fun processProjectJavaSourceFiles(processor: Processor<in VirtualFile>): Boolean =
      process(null, null, null, null, { file, _ -> processor.process(file) }, javaRoots = projectJavaSourceRoots)

  fun processJavaFilesWithJvmName(
      scope: GlobalSearchScope,
      name: String,
      processor: Processor<in VirtualFile>,
  ): Boolean = process(scope, null, name, null, { file, _ -> processor.process(file) })

  internal fun processWithStats(
      scope: GlobalSearchScope?,
      processor: Processor<in VirtualFile>,
      stats: ProcessStats,
      names: Set<String>? = null,
      onScopeRejected: ((VirtualFile) -> Unit)? = null,
  ): Boolean = process(
      scope, names, null, stats, { file, _ -> processor.process(file) },
      onScopeRejected = onScopeRejected?.let { reject -> { file, _ -> reject(file) } },
  )

  internal fun processForIndex(
      scope: GlobalSearchScope?,
      names: Set<String>?,
      stats: ProcessStats?,
      onScopeRejected: ((VirtualFile, BasicFileAttributes?) -> Unit)?,
      processor: (VirtualFile, BasicFileAttributes?) -> Boolean,
  ): Boolean = process(scope, names, null, stats, processor, onScopeRejected = onScopeRejected, attributesNeeded = true)

  private fun process(
      scope: GlobalSearchScope?,
      names: Set<String>?,
      javaJvmName: String?,
      stats: ProcessStats?,
      processor: (VirtualFile, BasicFileAttributes?) -> Boolean,
      javaRoots: List<Path>? = null,
      onScopeRejected: ((VirtualFile, BasicFileAttributes?) -> Unit)? = null,
      attributesNeeded: Boolean = false,
  ): Boolean {
    var attributes: BasicFileAttributes? = null
    val attributesConsumer: ((BasicFileAttributes) -> Unit)? = if (attributesNeeded) {
      { value -> attributes = value }
    } else null
    val active = registry.virtualFilesSnapshot()
    val seen = HashSet<Entry>()
    val roots = when {
      javaRoots != null -> javaRoots
      scope == null || scope.isSearchInLibraries() -> contentRoots + libraryRoots
      else -> contentRoots
    }
    stats?.roots = roots.size
    for (root in roots) {
      ProgressManager.checkCanceled()
      val snapshot = snapshot(root, stats)
      val groups = when {
        javaRoots != null -> snapshot.javaByJvmName.values
        javaJvmName != null -> listOfNotNull(snapshot.javaByJvmName[javaJvmName])
        names != null -> names.mapNotNull(snapshot.byName::get)
        else -> snapshot.byName.values
      }
      for (entries in groups) {
        for (entry in entries) {
          ProgressManager.checkCanceled()
          stats?.entriesSeen = stats?.entriesSeen?.plus(1) ?: 0
          if (!seen.add(entry)) {
            stats?.duplicateEntries = stats?.duplicateEntries?.plus(1) ?: 0
            continue
          }
          if (entry.archiveEntry == null && active.containsKey(entry.path)) {
            stats?.activeOverrides = stats?.activeOverrides?.plus(1) ?: 0
            continue
          }
          val local = entry.archiveEntry == null
          val sample = stats?.let {
            val ordinal = if (local) ++it.localEntries else ++it.archiveEntries
            it.samples(ordinal)
          } == true
          val virtualFileStartedAt = if (sample) System.nanoTime() else 0L
          attributes = null
          val file = try {
            entry.virtualFile(stats, attributesConsumer)
          } finally {
            if (sample && stats != null) {
              val elapsed = System.nanoTime() - virtualFileStartedAt
              if (local) {
                stats.localSamples++
                stats.localVirtualFileNs += elapsed
              } else {
                stats.archiveSamples++
                stats.archiveVirtualFileNs += elapsed
              }
            }
          }
          if (file == null) {
            stats?.missingVirtualFiles = stats?.missingVirtualFiles?.plus(1) ?: 0
            continue
          }
          stats?.recordFile(file, local, sample)
          val scopeStartedAt = if (sample) System.nanoTime() else 0L
          val inScope = scope == null || scope.contains(file)
          if (sample && stats != null) {
            stats.scopeSamples++
            stats.scopeNs += System.nanoTime() - scopeStartedAt
          }
          if (!inScope) {
            stats?.scopeRejected = stats?.scopeRejected?.plus(1) ?: 0
            if (onScopeRejected != null) {
              measureProcessor(stats, sample) { onScopeRejected(file, attributes) }
            }
            continue
          }
          stats?.processed = stats?.processed?.plus(1) ?: 0
          if (!measureProcessor(stats, sample) { processor(file, attributes) }) return false
        }
      }
    }
    for ((path, file) in active) {
      ProgressManager.checkCanceled()
      if (javaRoots != null && file.fileType != JavaFileType.INSTANCE) continue
      if (names != null && path.fileName.toString() !in names) continue
      if (javaJvmName != null && (!file.name.endsWith(".java", ignoreCase = true) ||
          JavaImplicitClassUtil.getJvmName(file.name) != javaJvmName)) continue
      if (!belongsToContent(path)) continue
      stats?.activeFiles = stats?.activeFiles?.plus(1) ?: 0
      val sample = stats?.let { it.samples(it.activeFiles) } == true
      stats?.recordFile(file, local = false, sample = sample)
      val scopeStartedAt = if (sample) System.nanoTime() else 0L
      val inScope = scope == null || scope.contains(file)
      if (sample && stats != null) {
        stats.scopeSamples++
        stats.scopeNs += System.nanoTime() - scopeStartedAt
      }
      if (!inScope) {
        stats?.activeScopeRejected = stats?.activeScopeRejected?.plus(1) ?: 0
        if (onScopeRejected != null) {
          measureProcessor(stats, sample) { onScopeRejected(file, null) }
        }
        continue
      }
      stats?.processed = stats?.processed?.plus(1) ?: 0
      if (!measureProcessor(stats, sample) { processor(file, null) }) return false
    }
    return true
  }

  private inline fun <T> measureProcessor(stats: ProcessStats?, sample: Boolean, action: () -> T): T {
    if (!sample || stats == null) return action()
    val startedAt = System.nanoTime()
    try {
      return action()
    } finally {
      stats.processorSamples++
      stats.processorNs += System.nanoTime() - startedAt
    }
  }

  fun contains(file: VirtualFile, scope: GlobalSearchScope? = null): Boolean {
    if (!file.isValid || (scope != null && !scope.contains(file))) return false
    val activePath = registry.pathForVirtualFile(file)
    if (activePath != null) return belongsToContent(activePath)
    val archive = "!/" in file.path
    if (!archive && !file.isInLocalFileSystem) return false
    val localPath = Path.of(file.path.substringBefore("!/")).toAbsolutePath().normalize()
    if (!archive && registry.virtualFile(localPath) != null) return false
    return Files.exists(localPath) && (belongsToContent(localPath) ||
        ((scope == null || scope.isSearchInLibraries()) && libraryRoots.any { localPath.startsWith(it) }))
  }

  private fun belongsToContent(path: Path): Boolean = contentRoots.any { path.startsWith(it) }

  fun ensureUpToDate(scope: GlobalSearchScope?) {
    val roots = if (scope == null || scope.isSearchInLibraries()) contentRoots + libraryRoots else contentRoots
    roots.forEach { root ->
      ProgressManager.checkCanceled()
      snapshot(root)
    }
  }

  private fun snapshot(root: Path, stats: ProcessStats? = null): Snapshot = synchronized(snapshots) {
    check(!closed) { "Analysis file set is closed" }
    snapshots[root]?.let {
      stats?.snapshotHits = stats?.snapshotHits?.plus(1) ?: 0
      return@synchronized it
    }
    stats?.snapshotBuilds = stats?.snapshotBuilds?.plus(1) ?: 0
    val startedAt = System.nanoTime()
    scan(root).also {
      snapshots[root] = it
      stats?.snapshotBuildUs = stats?.snapshotBuildUs?.plus((System.nanoTime() - startedAt) / 1_000L) ?: 0L
    }
  }

  private fun scan(root: Path): Snapshot {
    if (!Files.exists(root)) return Snapshot(emptyMap(), emptyMap())
    val byName = HashMap<String, MutableList<Entry>>()
    if (Files.isDirectory(root)) {
      Files.walk(root).use { paths ->
        val iterator = paths.iterator()
        while (iterator.hasNext()) {
          ProgressManager.checkCanceled()
          val path = iterator.next()
          byName.getOrPut(path.fileName.toString()) { ArrayList(1) }.add(Entry(path))
        }
      }
    } else if (root.fileName.toString().substringAfterLast('.').lowercase() in setOf("jar", "zip")) {
      ZipFile(root.toFile()).use { archive ->
        val entries = archive.entries()
        val paths = HashSet<String>()
        while (entries.hasMoreElements()) {
          ProgressManager.checkCanceled()
          val name = entries.nextElement().name.trimEnd('/')
          var path = name
          while (path.isNotEmpty() && paths.add(path)) {
            byName.getOrPut(path.substringAfterLast('/')) { ArrayList(1) }.add(Entry(root, path))
            path = path.substringBeforeLast('/', "")
          }
        }
      }
    } else {
      byName[root.fileName.toString()] = arrayListOf(Entry(root))
    }
    val javaByJvmName = HashMap<String, MutableList<Entry>>()
    for ((name, entries) in byName) {
      ProgressManager.checkCanceled()
      if (name.endsWith(".java", ignoreCase = true)) {
        javaByJvmName.getOrPut(JavaImplicitClassUtil.getJvmName(name)) { ArrayList(entries.size) }.addAll(entries)
      }
    }
    return Snapshot(byName, javaByJvmName)
  }

  override fun close() {
    synchronized(snapshots) {
      closed = true
      snapshots.clear()
    }
  }

  private fun minimalRoots(paths: List<Path>): List<Path> {
    val result = ArrayList<Path>()
    paths.map { it.toAbsolutePath().normalize() }.distinct().sortedBy { it.nameCount }.forEach { path ->
      if (result.none { path.startsWith(it) }) result.add(path)
    }
    return result
  }
}
