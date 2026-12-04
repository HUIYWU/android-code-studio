package com.tom.rv2ide.language.services.kotlin.backend.analysis.registrar

import com.tom.rv2ide.common.logging.IdeLogConfig
import com.tom.rv2ide.language.services.kotlin.logging.KlsLogs
import java.lang.ref.SoftReference
import java.lang.ref.WeakReference
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileTime
import org.jetbrains.kotlin.com.intellij.codeInspection.bytecodeAnalysis.BytecodeAnalysisIndex
import org.jetbrains.kotlin.com.intellij.codeInspection.bytecodeAnalysis.HMember
import org.jetbrains.kotlin.com.intellij.codeInspection.bytecodeAnalysis.ownerHash
import org.jetbrains.kotlin.com.intellij.psi.search.ProjectScope
import org.jetbrains.kotlin.com.intellij.openapi.fileTypes.FileType
import org.jetbrains.kotlin.com.intellij.psi.search.impl.VirtualFileEnumeration
import org.jetbrains.kotlin.com.intellij.openapi.vfs.local.CoreLocalVirtualFile
import org.jetbrains.kotlin.com.intellij.openapi.fileEditor.FileDocumentManager
import org.jetbrains.kotlin.com.intellij.openapi.progress.ProgressIndicator
import org.jetbrains.kotlin.com.intellij.openapi.progress.ProgressManager
import org.jetbrains.kotlin.com.intellij.openapi.project.Project
import org.jetbrains.kotlin.com.intellij.openapi.roots.ContentIterator
import org.jetbrains.kotlin.com.intellij.openapi.util.Condition
import org.jetbrains.kotlin.com.intellij.openapi.util.ThrowableComputable
import org.jetbrains.kotlin.com.intellij.openapi.vfs.VirtualFile
import org.jetbrains.kotlin.com.intellij.psi.PsiManager
import org.jetbrains.kotlin.com.intellij.psi.impl.cache.impl.id.IdIndex
import org.jetbrains.kotlin.com.intellij.psi.impl.cache.impl.id.IdIndexEntry
import org.jetbrains.kotlin.com.intellij.psi.impl.search.JavaNullMethodArgumentIndex
import org.jetbrains.kotlin.com.intellij.psi.search.FileTypeIndex
import org.jetbrains.kotlin.com.intellij.psi.search.FilenameIndex
import org.jetbrains.kotlin.com.intellij.psi.search.GlobalSearchScope
import org.jetbrains.kotlin.com.intellij.util.Processor
import org.jetbrains.kotlin.com.intellij.util.indexing.DumbModeAccessType
import org.jetbrains.kotlin.com.intellij.util.indexing.FileBasedIndex
import org.jetbrains.kotlin.com.intellij.util.indexing.FileBasedIndex.AllKeysQuery
import org.jetbrains.kotlin.com.intellij.util.indexing.FileBasedIndex.IndexWritingFile
import org.jetbrains.kotlin.com.intellij.util.indexing.FileBasedIndex.ProjectSpecificInputFilter
import org.jetbrains.kotlin.com.intellij.util.indexing.FileBasedIndex.ValueProcessor
import org.jetbrains.kotlin.com.intellij.util.indexing.FileContentImpl
import org.jetbrains.kotlin.com.intellij.util.indexing.ID
import org.jetbrains.kotlin.com.intellij.util.indexing.IdFilter
import java.util.LinkedHashMap
import java.util.concurrent.CancellationException
import org.jetbrains.kotlin.com.intellij.util.indexing.IndexedFileImpl
import java.util.concurrent.ConcurrentHashMap

@Suppress("UnstableApiUsage", "DEPRECATION", "UNCHECKED_CAST")
internal class LiveFileBasedIndex : FileBasedIndex() {
  private val projects = ConcurrentHashMap<Project, LiveProjectFiles>()
  private data class ActiveKey(val path: Path)
  private data class DiskStamp(val modified: FileTime, val size: Long, val fileKey: Any?)
  private data class IdSnapshot(
      val indexStamp: Long,
      val fileStamp: Long,
      val contentStamp: Long,
      val fileType: FileType,
      val accepted: Boolean,
      val textSource: Int,
      val diskStamp: DiskStamp?,
      val activeFile: WeakReference<VirtualFile>?,
      val masks: Map<IdIndexEntry, Int>,
  )
  private class IdSnapshotCache {
    private companion object {
      const val MAX_FILES = 65_536
      const val MAX_MASKS = 1_048_576L
      const val MAX_FILE_MASKS = 524_288
    }

    private val entries = LinkedHashMap<Any, IdSnapshot>(256, 0.75f, true)
    private var maskEntries = 0L

    @Synchronized
    fun get(key: Any): IdSnapshot? = entries[key]

    @Synchronized
    fun put(key: Any, value: IdSnapshot) {
      entries.remove(key)?.let { maskEntries -= it.masks.size }
      if (value.masks.size > MAX_FILE_MASKS) return
      entries[key] = value
      maskEntries += value.masks.size
      val iterator = entries.entries.iterator()
      while (entries.size > MAX_FILES || maskEntries > MAX_MASKS) {
        maskEntries -= iterator.next().value.masks.size
        iterator.remove()
      }
    }

    @Synchronized
    fun remove(key: Any) {
      entries.remove(key)?.let { maskEntries -= it.masks.size }
    }

    @Synchronized
    fun clear() {
      entries.clear()
      maskEntries = 0L
    }
  }
  private val idSnapshots = ConcurrentHashMap<Project, IdSnapshotCache>()

  private class IdQueryKey(
      val project: Project,
      val scope: GlobalSearchScope,
      val entry: IdIndexEntry,
      val fileSetRevision: Long,
      val mappingRevision: Long,
  ) {
    override fun equals(other: Any?): Boolean = other is IdQueryKey &&
        project === other.project && scope === other.scope && entry == other.entry &&
        fileSetRevision == other.fileSetRevision && mappingRevision == other.mappingRevision

    override fun hashCode(): Int {
      var result = System.identityHashCode(project)
      result = 31 * result + System.identityHashCode(scope)
      result = 31 * result + entry.hashCode()
      result = 31 * result + fileSetRevision.hashCode()
      return 31 * result + mappingRevision.hashCode()
    }
  }

  private class IdWordCandidateState(
      val fileSetRevision: Long,
      val mappingRevision: Long,
      val snapshots: Map<VirtualFile, IdSnapshot>,
      val candidates: LiveIdWordCandidates,
      val replacements: Map<VirtualFile, Map<IdIndexEntry, Int>> = emptyMap(),
  ) {
    fun processAll(
        keys: Set<IdIndexEntry>,
        scope: GlobalSearchScope,
        processor: (VirtualFile, Map<IdIndexEntry, Int>) -> Boolean,
    ): Boolean {
      if (!candidates.processAll(keys, scope, replacements.keys, processor)) return false
      for ((file, masks) in replacements) {
        ProgressManager.checkCanceled()
        if (!file.isValid || !scope.contains(file) || !keys.all(masks::containsKey)) continue
        if (!processor(file, masks)) return false
      }
      return true
    }
  }

  private class IdWordCandidateInputs {
    var snapshots: HashMap<VirtualFile, IdSnapshot>? = HashMap()
      private set
    private var maskCount = 0L

    fun add(file: VirtualFile, snapshot: IdSnapshot) {
      val entries = snapshots ?: return
      if (snapshot.masks.isEmpty()) return
      entries.put(file, snapshot)?.let { maskCount -= it.masks.size }
      maskCount += snapshot.masks.size
      if (entries.size > LiveIdWordCandidates.MAX_FILES || maskCount > LiveIdWordCandidates.MAX_POSTINGS) {
        snapshots = null
      }
    }
  }

  private class IdWordCandidateBuild(
      val project: Project,
      val fileSetRevision: Long,
      val mappingRevision: Long,
  ) {
    var candidates: IdWordCandidateState? = null

    fun matches(project: Project, fileSetRevision: Long, mappingRevision: Long): Boolean =
        this.project === project && this.fileSetRevision == fileSetRevision && this.mappingRevision == mappingRevision
  }

  private val idWordCandidates = ConcurrentHashMap<Project, IdWordCandidateState>()

  private class IdQueryCache(val summary: IdQuerySummary? = null) {
    private val entries = LinkedHashMap<IdQueryKey, Map<VirtualFile, Int>>(16, 0.75f, true)
    private var candidateCount = 0
    var wordCandidateBuild: IdWordCandidateBuild? = null

    fun get(key: IdQueryKey): Map<VirtualFile, Int>? {
      entries[key]?.let { return it }
      val includesLibraries = key.scope.isSearchInLibraries()
      val coveringKey = entries.keys.firstOrNull { cached ->
        cached.project === key.project && cached.entry == key.entry &&
            cached.fileSetRevision == key.fileSetRevision && cached.mappingRevision == key.mappingRevision &&
            cached.scope.isSearchInLibraries() == includesLibraries &&
            key.scope.intersectWith(cached.scope) === key.scope
      } ?: return null
      return entries[coveringKey]
    }

    fun put(key: IdQueryKey, candidates: Map<VirtualFile, Int>) {
      entries.remove(key)?.let { candidateCount -= it.size }
      entries[key] = candidates
      candidateCount += candidates.size
      val iterator = entries.entries.iterator()
      while (entries.size > 64 || candidateCount > 8192) {
        candidateCount -= iterator.next().value.size
        iterator.remove()
      }
    }
  }

  private class IdQueryCollector(keys: Collection<IdIndexEntry>) {
    var candidates: Map<IdIndexEntry, LinkedHashMap<VirtualFile, Int>>? =
        keys.associateWith { LinkedHashMap<VirtualFile, Int>() }
      private set
    private var candidateCount = 0

    fun add(file: VirtualFile, masks: Map<IdIndexEntry, Int>) {
      for ((entry, files) in candidates ?: return) {
        if (!masks.containsKey(entry)) continue
        if (files.put(file, masks.getValue(entry)) == null) candidateCount++
        if (candidateCount > 8192) {
          candidates = null
          return
        }
      }
    }
  }

  private val idQueryCache = ThreadLocal<IdQueryCache>()

  fun <T> withIdQueryCache(action: () -> T): T = withIdQueryCache(null, -1, -1L, action)

  fun <T> withIdQueryCache(file: Path?, version: Int, revision: Long, action: () -> T): T {
    val previous = idQueryCache.get()
    val summary = if (IdeLogConfig.shouldLogInfo()) IdQuerySummary() else null
    idQueryCache.set(IdQueryCache(summary))
    var completed = false
    try {
      return action().also { completed = true }
    } finally {
      if (previous == null) idQueryCache.remove() else idQueryCache.set(previous)
      summary?.let {
        KlsLogs.info(
            "Java IdIndex round perf: file={}, version={}, revision={}, queries={}, totalQueryUs={}, maxQueryUs={}, stopped={}, failed={}, enumerations={}, entriesSeen={}, rootSnapshotHits={}, rootSnapshotBuilds={}, enumerationUs={}, snapshots={}, cacheHits={}, rebuilt={}, binaryBuilds={}, textBuilds={}, queryCacheHits={}, wordTableHits={}, wordTableBuilds={}, wordTablePostings={}, wordTableSortUs={}, wordTableReuses={}, wordTableUpdatedFiles={}, wordTableUpdateUs={}, wordTableSize={}, wordTableOverrides={}, diskAttributeReads={}, diskAttributeReuses={}, completed={}",
            file, version, revision, it.queries, it.totalNs / 1_000L, it.maxNs / 1_000L,
            it.stopped, it.failed, it.enumerations, it.entriesSeen, it.rootSnapshotHits, it.rootSnapshotBuilds,
            it.enumerationNs / 1_000L, it.snapshots, it.cacheHits, it.rebuilt, it.binaryBuilds, it.textBuilds,
            it.queryCacheHits, it.wordTableHits, it.wordTableBuilds, it.wordTablePostings,
            it.wordTableSortNs / 1_000L, it.wordTableReuses, it.wordTableUpdatedFiles,
            it.wordTableUpdateNs / 1_000L, it.wordTableSize, it.wordTableOverrides,
            it.diskAttributeReads, it.diskAttributeReuses, completed,
        )
        it.enumeration?.let { enumeration ->
          KlsLogs.info(
              "Java IdIndex enumeration perf: file={}, version={}, revision={}, enumerations={}, enumerationUs={}, roots={}, rootSnapshotBuildUs={}, entriesSeen={}, duplicateEntries={}, activeOverrides={}, localEntries={}, archiveEntries={}, missingVirtualFiles={}, scopeRejected={}, activeScopeRejected={}, processed={}, activeFiles={}, directories={}, javaSources={}, javaClasses={}, otherFiles={}, localDirectories={}, localJavaSources={}, localJavaClasses={}, localOtherFiles={}, acceptedInputs={}, rejectedInputs={}, diskAttributeReads={}, diskAttributeReuses={}, sampleInterval={}, localSamples={}, localVfsSampleUs={}, archiveSamples={}, archiveVfsSampleUs={}, classificationSamples={}, classificationSampleUs={}, scopeSamples={}, scopeSampleUs={}, processorSamples={}, processorSampleUs={}, completed={}",
              file, version, revision, it.enumerations, it.enumerationNs / 1_000L,
              enumeration.roots, enumeration.snapshotBuildUs, enumeration.entriesSeen,
              enumeration.duplicateEntries, enumeration.activeOverrides,
              enumeration.localEntries, enumeration.archiveEntries, enumeration.missingVirtualFiles,
              enumeration.scopeRejected, enumeration.activeScopeRejected, enumeration.processed, enumeration.activeFiles,
              enumeration.directories, enumeration.javaSources, enumeration.javaClasses, enumeration.otherFiles,
              enumeration.localDirectories, enumeration.localJavaSources, enumeration.localJavaClasses, enumeration.localOtherFiles,
              it.acceptedInputs, it.rejectedInputs, it.diskAttributeReads, it.diskAttributeReuses,
              enumeration.sampleInterval, enumeration.localSamples, enumeration.localVirtualFileNs / 1_000L,
              enumeration.archiveSamples, enumeration.archiveVirtualFileNs / 1_000L,
              enumeration.classificationSamples, enumeration.classificationNs / 1_000L,
              enumeration.scopeSamples, enumeration.scopeNs / 1_000L,
              enumeration.processorSamples, enumeration.processorNs / 1_000L, completed,
          )
        }
      }
    }
  }

  private fun snapshotKey(file: VirtualFile, activePath: Path?): Any {
    activePath?.let { return ActiveKey(it) }
    return if (file is CoreLocalVirtualFile) Path.of(file.path).toAbsolutePath().normalize() else file
  }
  private val bytecodeIndex by lazy { BytecodeAnalysisIndex() }
  private val bytecodeIndexer by lazy { bytecodeIndex.indexer }
  private val bytecodeInputFilter by lazy { bytecodeIndex.inputFilter as FileBasedIndex.FileTypeSpecificInputFilter }
  private val bytecodeFileTypes by lazy {
    buildSet<FileType> { bytecodeInputFilter.registerFileTypesUsedForIndexing { add(it) } }
  }
  private val idExtension by lazy { IdIndex() }
  private val idInputFilter by lazy { idExtension.inputFilter as ProjectSpecificInputFilter }
  private val idIndexer by lazy { idExtension.indexer }
  private val dumbModeAccess = ThreadLocal<DumbModeAccessType>()

  private class IdQuerySummary {
    var queries = 0
    var totalNs = 0L
    var maxNs = 0L
    var stopped = 0
    var failed = 0
    var enumerations = 0
    var entriesSeen = 0L
    var rootSnapshotHits = 0
    var rootSnapshotBuilds = 0
    var enumerationNs = 0L
    var snapshots = 0L
    var cacheHits = 0L
    var rebuilt = 0
    var binaryBuilds = 0
    var textBuilds = 0
    var queryCacheHits = 0
    var wordTableHits = 0
    var wordTableBuilds = 0
    var wordTablePostings = 0L
    var wordTableSortNs = 0L
    var wordTableReuses = 0
    var wordTableUpdatedFiles = 0
    var wordTableUpdateNs = 0L
    var wordTableSize = 0
    var wordTableOverrides = 0
    var diskAttributeReads = 0L
    var diskAttributeReuses = 0L
    var acceptedInputs = 0L
    var rejectedInputs = 0L
    var enumeration: LiveProjectFiles.ProcessStats? = null

    fun record(stats: IdQueryStats, durationNs: Long, outcome: String) {
      queries++
      totalNs += durationNs
      maxNs = maxOf(maxNs, durationNs)
      if (outcome == "stopped") stopped++
      if (outcome == "failed" || outcome == "cancelled") failed++
      enumerations += stats.enumerations
      entriesSeen += stats.entriesSeen
      rootSnapshotHits += stats.rootSnapshotHits
      rootSnapshotBuilds += stats.rootSnapshotBuilds
      enumerationNs += stats.enumerationNs
      snapshots += stats.snapshots
      cacheHits += stats.cacheHits
      rebuilt += stats.rebuilt
      binaryBuilds += stats.binaryBuilds
      textBuilds += stats.textBuilds
      queryCacheHits += stats.queryCacheHits
      wordTableHits += stats.wordTableHits
      wordTableBuilds += stats.wordTableBuilds
      wordTablePostings += stats.wordTablePostings
      wordTableSortNs += stats.wordTableSortNs
      wordTableReuses += stats.wordTableReuses
      wordTableUpdatedFiles += stats.wordTableUpdatedFiles
      wordTableUpdateNs += stats.wordTableUpdateNs
      wordTableSize = maxOf(wordTableSize, stats.wordTableSize)
      wordTableOverrides = maxOf(wordTableOverrides, stats.wordTableOverrides)
      diskAttributeReads += stats.diskAttributeReads
      diskAttributeReuses += stats.diskAttributeReuses
      acceptedInputs += stats.acceptedInputs
      rejectedInputs += stats.rejectedInputs
      stats.enumeration?.let { current ->
        val accumulated = enumeration
        if (accumulated == null) enumeration = current else accumulated.add(current)
      }
    }
  }

  private class IdQueryStats {
    var enumerations = 0
    var entriesSeen = 0L
    var rootSnapshotHits = 0
    var rootSnapshotBuilds = 0
    var enumerationNs = 0L
    var wordTableBuilds = 0
    var snapshots = 0
    var queryCacheHits = 0
    var wordTableHits = 0
    var wordTablePostings = 0
    var wordTableSortNs = 0L
    var wordTableReuses = 0
    var wordTableUpdatedFiles = 0
    var wordTableUpdateNs = 0L
    var wordTableSize = 0
    var wordTableOverrides = 0
    var diskAttributeReads = 0
    var diskAttributeReuses = 0
    var acceptedInputs = 0
    var rejectedInputs = 0
    var enumeration: LiveProjectFiles.ProcessStats? = null
    var cacheHits = 0
    var rebuilt = 0
    var binaryBuilds = 0
    var textBuilds = 0
  }

  private fun traceIdQuery(enabled: Boolean, action: (IdQueryStats?) -> Boolean): Boolean {
    val summary = idQueryCache.get()?.summary
    if (!enabled || summary == null) return action(null)
    val stats = IdQueryStats()
    val startedAt = System.nanoTime()
    var outcome = "failed"
    try {
      return action(stats).also { outcome = if (it) "completed" else "stopped" }
    } catch (cancelled: CancellationException) {
      outcome = "cancelled"
      throw cancelled
    } finally {
      summary.record(stats, System.nanoTime() - startedAt, outcome)
    }
  }

  override fun getCurrentDumbModeAccessType(project: Project?): DumbModeAccessType? = dumbModeAccess.get()

  override fun <T, E : Throwable> ignoreDumbMode(
      dumbModeAccessType: DumbModeAccessType, computable: ThrowableComputable<T, E>,
  ): T {
    val previous = dumbModeAccess.get()
    dumbModeAccess.set(dumbModeAccessType)
    try {
      return computable.compute()
    } finally {
      if (previous == null) dumbModeAccess.remove() else dumbModeAccess.set(previous)
    }
  }

  override fun <T> inheritCurrentDumbAccessType(processor: Processor<in T>): Processor<in T> {
    val access = dumbModeAccess.get() ?: return processor
    return Processor { value ->
      ignoreDumbMode(access, ThrowableComputable<Boolean, RuntimeException> { processor.process(value) })
    }
  }

  fun bind(project: Project, files: LiveProjectFiles) {
    check(projects.putIfAbsent(project, files) == null) { "Analysis project file set already registered" }
    idSnapshots[project] = IdSnapshotCache()
  }

  fun unbind(project: Project) {
    projects.remove(project)
    idSnapshots.remove(project)
    idWordCandidates.remove(project)
  }

  private fun projectFiles(project: Project?): List<Pair<Project, LiveProjectFiles>> =
      if (project == null) projects.entries.map { it.key to it.value }
      else listOf(project to checkNotNull(projects[project]) { "Analysis project file set is not registered" })

  private fun fileSets(project: Project?): Collection<LiveProjectFiles> = projectFiles(project).map { it.second }

  fun coversActiveIdSearch(project: Project, file: VirtualFile): Boolean {
    val files = checkNotNull(projects[project]) { "Analysis project file set is not registered" }
    return files.containsActiveFile(file) && idInputFilter.acceptInput(IndexedFileImpl(file, project))
  }

  private fun idSnapshot(
      project: Project,
      file: VirtualFile,
      stats: IdQueryStats? = null,
      attributes: BasicFileAttributes? = null,
  ): IdSnapshot {
    if (stats != null) stats.snapshots++
    val files = checkNotNull(projects[project]) { "Analysis project file set is not registered" }
    val cache = checkNotNull(idSnapshots[project]) { "Analysis IdIndex cache is not registered" }
    ProgressManager.checkCanceled()
    val indexStamp = files.fileSetRevision
    val fileStamp = file.modificationStamp
    val input = IndexedFileImpl(file, project)
    val fileType = input.fileType
    val activePath = files.activePath(file)
    val accepted = file.isValid && idInputFilter.acceptInput(input)
    if (stats != null) {
      if (accepted) stats.acceptedInputs++ else stats.rejectedInputs++
    }
    val provider = if (activePath != null && accepted && !fileType.isBinary) PsiManager.getInstance(project).findCachedViewProvider(file) else null
    val document = if (activePath != null && accepted && !fileType.isBinary) FileDocumentManager.getInstance().getCachedDocument(file) else null
    val textSource = when {
      provider != null -> 1
      document != null -> 2
      else -> 0
    }
    val contentStamp = provider?.modificationStamp ?: document?.modificationStamp ?: fileStamp
    val key = snapshotKey(file, activePath)
    val diskStamp = if (accepted && textSource == 0 && "!/" !in file.path) {
      if (attributes != null) {
        if (stats != null) stats.diskAttributeReuses++
        DiskStamp(attributes.lastModifiedTime(), attributes.size(), attributes.fileKey())
      } else {
        if (stats != null) stats.diskAttributeReads++
        try {
          val current = Files.readAttributes(Path.of(file.path), BasicFileAttributes::class.java)
          DiskStamp(current.lastModifiedTime(), current.size(), current.fileKey())
        } catch (_: java.nio.file.NoSuchFileException) {
          null
        }
      }
    } else null
    val previous = cache.get(key)
    val sameInput = previous != null && previous.fileType == fileType && previous.accepted == accepted &&
        previous.textSource == textSource && previous.diskStamp == diskStamp &&
        (key !is ActiveKey || previous.activeFile?.get() === file)
    if (previous != null && sameInput && previous.indexStamp == indexStamp &&
        previous.fileStamp == fileStamp && previous.contentStamp == contentStamp) {
      if (stats != null) stats.cacheHits++
      return previous
    }
    val masks = if (accepted) {
      val text = provider?.contents ?: document?.immutableCharSequence
      val content = if (text == null) FileContentImpl.createByFile(file, project)
      else FileContentImpl.createByText(file, text, project)
      idIndexer.map(content)
    } else emptyMap()
    val snapshot = IdSnapshot(
        indexStamp, fileStamp, contentStamp, fileType, accepted, textSource, diskStamp,
        if (key is ActiveKey) WeakReference(file) else null, masks,
    )
    cache.put(key, snapshot)
    if (stats != null) {
      stats.rebuilt++
      if (accepted) {
        if (input.fileType.isBinary) stats.binaryBuilds++ else stats.textBuilds++
      }
    }
    return snapshot
  }

  private fun processProjectFiles(
      project: Project?,
      scope: GlobalSearchScope?,
      names: Set<String>? = null,
      inFile: VirtualFile? = null,
      stats: IdQueryStats? = null,
      onScopeRejected: ((Project, VirtualFile, BasicFileAttributes?) -> Unit)? = null,
      processor: (Project, VirtualFile, BasicFileAttributes?) -> Boolean,
  ): Boolean {
    for ((owner, files) in projectFiles(project)) {
      val processStats = if (stats != null && inFile == null) LiveProjectFiles.ProcessStats(sampleInterval = 64) else null
      val startedAt = if (processStats != null) System.nanoTime() else 0L
      try {
        val completed = if (inFile != null) {
          ProgressManager.checkCanceled()
          !files.contains(inFile, scope) || processor(owner, inFile, null)
        } else {
          files.processForIndex(
              scope, names, processStats,
              onScopeRejected?.let { reject -> { file, attributes -> reject(owner, file, attributes) } },
          ) { file, attributes -> !file.isValid || processor(owner, file, attributes) }
        }
        if (!completed) return false
      } finally {
        if (processStats != null && stats != null) {
          stats.enumerations++
          stats.entriesSeen += processStats.entriesSeen
          stats.diskAttributeReads += processStats.diskAttributeReads
          stats.rootSnapshotHits += processStats.snapshotHits
          stats.rootSnapshotBuilds += processStats.snapshotBuilds
          stats.enumerationNs += System.nanoTime() - startedAt
          val accumulated = stats.enumeration
          if (accumulated == null) stats.enumeration = processStats else accumulated.add(processStats)
        }
      }
    }
    return true
  }

  private fun prepareIdWordCandidates(
      project: Project,
      files: LiveProjectFiles,
      fileSetRevision: Long,
      mappingRevision: Long,
      inputs: IdWordCandidateInputs,
      stats: IdQueryStats?,
  ): IdWordCandidateState? {
    val snapshots = inputs.snapshots ?: run {
      idWordCandidates.remove(project)
      return null
    }
    val previous = idWordCandidates[project]?.takeIf {
      it.fileSetRevision == fileSetRevision && it.mappingRevision == mappingRevision
    }
    val replacements = HashMap<VirtualFile, Map<IdIndexEntry, Int>>()
    var changed = 0
    if (previous != null) {
      replacements.putAll(previous.replacements)
      for ((file, snapshot) in snapshots) {
        ProgressManager.checkCanceled()
        if (previous.snapshots[file]?.masks !== snapshot.masks) {
          replacements[file] = snapshot.masks
          changed++
        }
      }
      for (file in previous.snapshots.keys) {
        ProgressManager.checkCanceled()
        if (file !in snapshots) {
          replacements[file] = emptyMap()
          changed++
        }
      }
    }
    val next = if (previous != null && replacements.size <= 64 &&
        replacements.values.sumOf { it.size.toLong() } <= 65_536L) {
      if (stats != null) stats.wordTableReuses++
      if (changed == 0) previous
      else IdWordCandidateState(fileSetRevision, mappingRevision, snapshots, previous.candidates, replacements)
    } else {
      val builder = LiveIdWordCandidates.Builder()
      for ((file, snapshot) in snapshots) {
        ProgressManager.checkCanceled()
        builder.add(file, snapshot.masks)
      }
      val table = builder.finish() ?: run {
        idWordCandidates.remove(project)
        return null
      }
      if (stats != null) {
        stats.wordTableBuilds++
        stats.wordTablePostings += table.postingCount
      }
      IdWordCandidateState(fileSetRevision, mappingRevision, snapshots, table)
    }
    ProgressManager.checkCanceled()
    var published = false
    projects.computeIfPresent(project) { _, current ->
      if (current === files && files.fileSetRevision == fileSetRevision &&
          files.fileMappingRevision == mappingRevision) {
        idWordCandidates[project] = next
        published = true
      }
      current
    }
    if (!published) return null
    if (stats != null) {
      stats.wordTableUpdatedFiles += changed
      stats.wordTableSize = next.candidates.postingCount
      stats.wordTableOverrides = next.replacements.size
    }
    return next
  }

  private fun processIdQueryFiles(
      scope: GlobalSearchScope,
      keys: Set<IdIndexEntry>,
      requireAllKeys: Boolean,
      stats: IdQueryStats?,
      processor: (Project, VirtualFile, Map<IdIndexEntry, Int>) -> Boolean,
  ): Boolean {
    val cache = idQueryCache.get()?.takeIf { keys.size <= 64 }
        ?: return processProjectFiles(scope.project, scope, stats = stats) { project, file, attributes ->
          processor(project, file, idSnapshot(project, file, stats, attributes).masks)
        }
    for ((project, files) in projectFiles(scope.project)) {
      ProgressManager.checkCanceled()
      val fileSetRevision = files.fileSetRevision
      val mappingRevision = files.fileMappingRevision
      idWordCandidates[project]?.let { state ->
        if (state.fileSetRevision != fileSetRevision || state.mappingRevision != mappingRevision) {
          idWordCandidates.remove(project, state)
        }
      }
      val queryKeys = keys.associateWith {
        IdQueryKey(project, scope, it, fileSetRevision, mappingRevision)
      }
      val cached = LinkedHashMap<IdIndexEntry, Map<VirtualFile, Int>>()
      for ((entry, key) in queryKeys) cache.get(key)?.let { cached[entry] = it }
      val seed = if (requireAllKeys) {
        cached.values.minByOrNull { it.size }?.keys
      } else if (cached.size == keys.size) {
        LinkedHashSet<VirtualFile>().apply { cached.values.forEach { addAll(it.keys) } }
      } else null
      if (seed != null) {
        if (stats != null) stats.queryCacheHits += cached.size
        for (file in seed) {
          ProgressManager.checkCanceled()
          if (!file.isValid || !scope.contains(file)) continue
          val masks = if (cached.size != keys.size) idSnapshot(project, file, stats).masks
          else HashMap<IdIndexEntry, Int>().apply {
            cached.forEach { (entry, candidates) -> candidates[file]?.let { put(entry, it) } }
          }
          if (!processor(project, file, masks)) return false
        }
      } else {
        val existingBuild = cache.wordCandidateBuild
        val wordCandidates = existingBuild?.takeIf {
          scope.project === project && (requireAllKeys || keys.size == 1) &&
              it.matches(project, fileSetRevision, mappingRevision)
        }?.candidates
        if (wordCandidates != null) {
          val sortStartedAt = if (stats != null) System.nanoTime() else 0L
          if (wordCandidates.candidates.sortIfNeeded() && stats != null) {
            stats.wordTableSortNs += System.nanoTime() - sortStartedAt
          }
          if (stats != null) stats.wordTableHits++
          if (!wordCandidates.processAll(keys, scope) { file, masks -> processor(project, file, masks) }) return false
          continue
        }
        val build = if (existingBuild == null && scope.project === project &&
            scope.isSearchInLibraries()) {
          IdWordCandidateBuild(project, fileSetRevision, mappingRevision).also { cache.wordCandidateBuild = it }
        } else null
        val inputs = build?.let { IdWordCandidateInputs() }
        val rejectedSink: ((Project, VirtualFile, BasicFileAttributes?) -> Unit)? = if (inputs == null) null else { owner, file, attributes ->
          inputs.add(file, idSnapshot(owner, file, stats, attributes))
        }
        val collector = IdQueryCollector(keys)
        val completed = processProjectFiles(project, scope, stats = stats, onScopeRejected = rejectedSink) { owner, file, attributes ->
          val snapshot = idSnapshot(owner, file, stats, attributes)
          inputs?.add(file, snapshot)
          collector.add(file, snapshot.masks)
          processor(owner, file, snapshot.masks)
        }
        if (!completed) return false
        ProgressManager.checkCanceled()
        if (files.fileSetRevision == fileSetRevision && files.fileMappingRevision == mappingRevision) {
          if (build != null && inputs != null) {
            val updateStartedAt = if (stats != null) System.nanoTime() else 0L
            try {
              build.candidates = prepareIdWordCandidates(
                  project, files, fileSetRevision, mappingRevision, inputs, stats,
              )
            } finally {
              if (stats != null) stats.wordTableUpdateNs += System.nanoTime() - updateStartedAt
            }
          }
          collector.candidates?.forEach { (entry, candidates) ->
            cache.put(queryKeys.getValue(entry), candidates)
          }
        }
      }
    }
    ProgressManager.checkCanceled()
    return true
  }

  private fun matchesId(
      masks: Map<IdIndexEntry, Int>, keys: Set<*>, valueChecker: Condition<*>?, requireAllKeys: Boolean,
  ): Boolean {
    for (entry in keys) {
      ProgressManager.checkCanceled()
      val indexEntry = entry as IdIndexEntry
      val matched = masks.containsKey(indexEntry) && acceptsValue(valueChecker, masks[indexEntry])
      if (requireAllKeys && !matched) return false
      if (!requireAllKeys && matched) return true
    }
    return requireAllKeys
  }

  private fun acceptsValue(valueChecker: Condition<*>?, value: Any?): Boolean =
      (valueChecker as Condition<Any?>?)?.value(value) != false

  private fun requireSupported(id: ID<*, *>) {
    if (id != FilenameIndex.NAME && id != FileTypeIndex.NAME && id != IdIndex.NAME) {
      throw UnsupportedOperationException("Analysis content index is not implemented: $id")
    }
    if (id == IdIndex.NAME && !IdIndexEntry.useStrongerHash()) {
      throw UnsupportedOperationException("Analysis IdIndex requires the official trigram index when strong hashes are disabled")
    }
  }

  private fun requireNoIdFilter(filter: IdFilter?) {
    if (filter != null) throw UnsupportedOperationException("Core VFS does not provide persistent file IDs for IdFilter")
  }

  private fun key(id: ID<*, *>, file: VirtualFile): Any? = when (id) {
    FilenameIndex.NAME -> file.name
    FileTypeIndex.NAME -> if (file.isDirectory) null else file.fileType
    else -> throw UnsupportedOperationException("Analysis content index is not implemented: $id")
  }

  private fun matches(
      id: ID<*, *>,
      project: Project,
      file: VirtualFile,
      keys: Set<*>,
      valueChecker: Condition<*>?,
      requireAllKeys: Boolean,
      stats: IdQueryStats? = null,
      attributes: BasicFileAttributes? = null,
  ): Boolean {
    if (id == IdIndex.NAME) {
      return matchesId(idSnapshot(project, file, stats, attributes).masks, keys, valueChecker, requireAllKeys)
    }
    val actualKey = key(id, file) ?: return false
    return (!requireAllKeys || keys.size == 1) && actualKey in keys && acceptsValue(valueChecker, null)
  }

  private fun process(
      id: ID<*, *>,
      scope: GlobalSearchScope,
      keys: Collection<*>,
      processor: Processor<in VirtualFile>,
      valueChecker: Condition<*>? = null,
      requireAllKeys: Boolean = true,
  ): Boolean {
    requireSupported(id)
    val distinctKeys = keys.toSet()
    if (distinctKeys.isEmpty()) return true
    val names = if (id == FilenameIndex.NAME) distinctKeys.map { it as String }.toSet() else null
    val emitted = if (scope.project == null) HashSet<VirtualFile>() else null
    return traceIdQuery(id == IdIndex.NAME) { stats ->
      if (id == IdIndex.NAME) {
        processIdQueryFiles(scope, distinctKeys as Set<IdIndexEntry>, requireAllKeys, stats) { _, file, masks ->
          !matchesId(masks, distinctKeys, valueChecker, requireAllKeys) ||
              (emitted != null && !emitted.add(file)) || processor.process(file)
        }
      } else {
        processProjectFiles(scope.project, scope, names, stats = stats) { project, file, attributes ->
          !matches(id, project, file, distinctKeys, valueChecker, requireAllKeys, stats, attributes) ||
              (emitted != null && !emitted.add(file)) || processor.process(file)
        }
      }
    }
  }

  override fun iterateIndexableFiles(processor: ContentIterator, project: Project, indicator: ProgressIndicator?) {
    for (files in fileSets(project)) {
      if (!files.process(null, null, Processor { file ->
            indicator?.checkCanceled()
            processor.processFile(file)
          })) return
    }
  }

  override fun getFileBeingCurrentlyIndexed(): VirtualFile? = null

  override fun getFileWritingCurrentlyIndexes(): IndexWritingFile? = null

  override fun findFileById(project: Project?, id: Int): VirtualFile? =
      throw UnsupportedOperationException("Core VFS does not provide persistent file IDs")

  override fun <K, V> getValues(indexId: ID<K, V>, dataKey: K & Any, filter: GlobalSearchScope): List<V> {
    requireSupported(indexId)
    if (indexId != IdIndex.NAME) {
      val found = !process(indexId, filter, listOf(dataKey), Processor { false })
      return if (found) listOf(null as V) else emptyList()
    }
    val result = LinkedHashSet<V>()
    processValues(indexId, dataKey, null, ValueProcessor { _, value -> result.add(value); true }, filter)
    return result.toList()
  }

  override fun <K, V> getContainingFiles(indexId: ID<K, V>, dataKey: K & Any, filter: GlobalSearchScope): Collection<VirtualFile> {
    if (dataKey is HMember && indexId == bytecodeIndex.name) return bytecodeContainingFiles(dataKey, filter)
    val result = ArrayList<VirtualFile>()
    process(indexId, filter, listOf(dataKey), Processor { result.add(it); true })
    return result
  }

  private val libraryMemberKeys = org.jetbrains.kotlin.com.intellij.openapi.util.Key.create<SoftReference<Set<HMember>>>("acs.library.bytecode.members")

  private fun bytecodeContainingFiles(key: HMember, scope: GlobalSearchScope): Collection<VirtualFile> {
    ProgressManager.checkCanceled()
    val project = requireNotNull(scope.project) { "Analysis bytecode index requires a project" }
    val files = checkNotNull(projects[project]) { "Analysis project file set is not registered" }
    val libraryScope = scope === ProjectScope.getLibrariesScope(project)
    val candidates = if (libraryScope) {
      project.getService(LiveLibraryBytecodeRoots::class.java).candidates(key.ownerHash())
    } else {
      VirtualFileEnumeration.extract(scope)?.filesIfCollection
          ?: throw UnsupportedOperationException("Analysis bytecode index requires the project libraries or an enumerable file scope")
    }
    val result = LinkedHashSet<VirtualFile>()
    for (file in candidates) {
      ProgressManager.checkCanceled()
      if (!file.isValid || file.isDirectory || file.fileType !in bytecodeFileTypes) continue
      if (!scope.contains(file) || (!libraryScope && !files.contains(file)) || !bytecodeInputFilter.acceptInput(file)) continue
      val cached = if (libraryScope) file.getUserData(libraryMemberKeys)?.get() else null
      val keys = cached ?: bytecodeIndexer.map(FileContentImpl.createByFile(file, project)).keys.also {
        if (libraryScope) file.putUserData(libraryMemberKeys, SoftReference<Set<HMember>>(it))
      }
      if (key in keys) result.add(file)
    }
    return result
  }

  override fun <K, V> getContainingFilesIterator(indexId: ID<K, V>, dataKey: K & Any, filter: GlobalSearchScope): Iterator<VirtualFile> =
      getContainingFiles(indexId, dataKey, filter).iterator()

  override fun <K, V> processValues(
      indexId: ID<K, V>, dataKey: K & Any, inFile: VirtualFile?, processor: ValueProcessor<in V>, filter: GlobalSearchScope,
  ): Boolean = processValues(indexId, dataKey, inFile, processor, filter, null)

  override fun <K, V> processValues(
      indexId: ID<K, V>, dataKey: K & Any, inFile: VirtualFile?, processor: ValueProcessor<in V>,
      filter: GlobalSearchScope, idFilter: IdFilter?,
  ): Boolean {
    requireSupported(indexId)
    requireNoIdFilter(idFilter)
    val names = if (indexId == FilenameIndex.NAME) setOf(dataKey as String) else null
    val emitted = if (filter.project == null) HashSet<Pair<VirtualFile, Any?>>() else null
    return traceIdQuery(indexId == IdIndex.NAME) { stats ->
      if (indexId == IdIndex.NAME && inFile == null) {
        val entry = dataKey as IdIndexEntry
        processIdQueryFiles(filter, setOf(entry), true, stats) { _, file, masks ->
          if (!masks.containsKey(entry)) true
          else {
            val value = masks.getValue(entry)
            (emitted != null && !emitted.add(file to value)) || processor.process(file, value as V)
          }
        }
      } else {
        processProjectFiles(filter.project, filter, names, inFile, stats) { project, file, attributes ->
          if (indexId == IdIndex.NAME) {
            val masks = idSnapshot(project, file, stats, attributes).masks
            val entry = dataKey as IdIndexEntry
            if (!masks.containsKey(entry)) return@processProjectFiles true
            val value = masks[entry]
            (emitted != null && !emitted.add(file to value)) || processor.process(file, value as V)
          } else {
            key(indexId, file) != dataKey || (emitted != null && !emitted.add(file to null)) || processor.process(file, null as V)
          }
        }
      }
    }
  }

  override fun <K, V> getIndexModificationStamp(indexId: ID<K, V>, project: Project): Long {
    requireSupported(indexId)
    return fileSets(project).sumOf { it.modificationStamp }
  }

  override fun <K, V> processFilesContainingAllKeys(
      indexId: ID<K, V>, dataKeys: Collection<K>, filter: GlobalSearchScope,
      valueChecker: Condition<in V>?, processor: Processor<in VirtualFile>,
  ): Boolean {
    return process(indexId, filter, dataKeys, processor, valueChecker)
  }

  override fun processFilesContainingAllKeys(
      queries: Collection<AllKeysQuery<*, *>>, filter: GlobalSearchScope, processor: Processor<in VirtualFile>,
  ): Boolean {
    val prepared = queries.map { query ->
      requireSupported(query.indexId)
      Triple(query.indexId, query.dataKeys.toSet(), query.valueChecker)
    }
    if (prepared.isEmpty() || prepared.any { it.second.isEmpty() }) return true
    val names = prepared.firstOrNull { it.first == FilenameIndex.NAME }?.second?.map { it as String }?.toSet()
    val emitted = if (filter.project == null) HashSet<VirtualFile>() else null
    return traceIdQuery(prepared.any { it.first == IdIndex.NAME }) { stats ->
      if (prepared.all { it.first == IdIndex.NAME }) {
        val keys = prepared.flatMapTo(LinkedHashSet()) { it.second as Set<IdIndexEntry> }
        processIdQueryFiles(filter, keys, true, stats) { _, file, masks ->
          val matched = prepared.all { (_, entries, checker) -> matchesId(masks, entries, checker, true) }
          !matched || (emitted != null && !emitted.add(file)) || processor.process(file)
        }
      } else {
        processProjectFiles(filter.project, filter, names, stats = stats) { project, file, attributes ->
          val matched = prepared.all { (id, keys, checker) -> matches(id, project, file, keys, checker, true, stats, attributes) }
          !matched || (emitted != null && !emitted.add(file)) || processor.process(file)
        }
      }
    }
  }

  override fun <K, V> processFilesContainingAnyKey(
      indexId: ID<K, V>, dataKeys: Collection<K>, filter: GlobalSearchScope, idFilter: IdFilter?,
      valueChecker: Condition<in V>?, processor: Processor<in VirtualFile>,
  ): Boolean {
    requireSupported(indexId)
    requireNoIdFilter(idFilter)
    if (dataKeys.isEmpty()) return true
    return process(indexId, filter, dataKeys, processor, valueChecker, requireAllKeys = false)
  }

  override fun <K> getAllKeys(indexId: ID<K, *>, project: Project): Collection<K> {
    val result = LinkedHashSet<K>()
    processAllKeys(indexId, Processor { result.add(it); true }, project)
    return result
  }

  override fun <K> processAllKeys(indexId: ID<K, *>, processor: Processor<in K>, project: Project?): Boolean =
      processKeys(indexId, processor, project, null)

  private fun <K> processKeys(
      indexId: ID<K, *>, processor: Processor<in K>, project: Project?, scope: GlobalSearchScope?,
  ): Boolean {
    requireSupported(indexId)
    val seen = HashSet<K>()
    return traceIdQuery(indexId == IdIndex.NAME) { stats ->
      processProjectFiles(project, scope, stats = stats) { owner, file, attributes ->
        val keys = if (indexId == IdIndex.NAME) idSnapshot(owner, file, stats, attributes).masks.keys
        else listOfNotNull(key(indexId, file))
        keys.all { value ->
          ProgressManager.checkCanceled()
          val dataKey = value as K
          return@all !seen.add(dataKey) || processor.process(dataKey)
        }
      }
    }
  }

  override fun <K> processAllKeys(
      indexId: ID<K, *>, processor: Processor<in K>, scope: GlobalSearchScope, idFilter: IdFilter?,
  ): Boolean {
    requireNoIdFilter(idFilter)
    return processKeys(indexId, processor, scope.project, scope)
  }

  override fun <K> ensureUpToDate(indexId: ID<K, *>, project: Project?, filter: GlobalSearchScope?) {
    requireSupported(indexId)
    fileSets(project ?: filter?.project).forEach { it.ensureUpToDate(filter) }
  }

  override fun requestRebuild(indexId: ID<*, *>, throwable: Throwable) {
    requireSupported(indexId)
    invalidateCaches()
  }

  override fun <K> scheduleRebuild(indexId: ID<K, *>, e: Throwable) = requestRebuild(indexId, e)

  override fun requestReindex(file: VirtualFile) {
    for ((project, files) in projects) {
      files.invalidate()
      idSnapshots[project]?.remove(snapshotKey(file, files.activePath(file)))
      idWordCandidates.remove(project)
    }
  }

  override fun invalidateCaches() {
    projects.values.forEach { it.invalidate() }
    idSnapshots.values.forEach { it.clear() }
    idWordCandidates.clear()
  }

  override fun <K, V> getFilesWithKey(
      indexId: ID<K, V>, dataKeys: Set<K>, processor: Processor<in VirtualFile>, filter: GlobalSearchScope,
  ): Boolean {
    if (indexId == JavaNullMethodArgumentIndex.INDEX_ID) {
      val project = requireNotNull(filter.project) { "Analysis null argument index requires a project scope" }
      return project.getService(LiveJavaNullArgumentIndex::class.java)
          .process(dataKeys as Set<JavaNullMethodArgumentIndex.MethodCallData>, filter, processor)
    }
    return processFilesContainingAllKeys(indexId, dataKeys, filter, null, processor)
  }

  override fun <K, V> getFileData(id: ID<K, V>, virtualFile: VirtualFile, project: Project): Map<K, V> {
    requireSupported(id)
    if (!virtualFile.isValid || fileSets(project).none { it.contains(virtualFile) }) return emptyMap()
    if (id == IdIndex.NAME) {
      return idSnapshot(project, virtualFile).masks as Map<K, V>
    }
    val value = key(id, virtualFile) ?: return emptyMap()
    return mapOf((value as K) to (null as V))
  }

  override fun <V> getSingleEntryIndexData(id: ID<Int, V>, virtualFile: VirtualFile, project: Project): V? =
      throw UnsupportedOperationException("Analysis single-entry content index is not implemented: $id")
}
