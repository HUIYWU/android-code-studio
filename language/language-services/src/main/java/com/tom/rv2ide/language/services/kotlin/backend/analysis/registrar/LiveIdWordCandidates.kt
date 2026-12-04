package com.tom.rv2ide.language.services.kotlin.backend.analysis.registrar

import java.util.Arrays
import org.jetbrains.kotlin.com.intellij.openapi.progress.ProgressManager
import org.jetbrains.kotlin.com.intellij.openapi.vfs.VirtualFile
import org.jetbrains.kotlin.com.intellij.psi.impl.cache.impl.id.IdEntryToScopeMap
import org.jetbrains.kotlin.com.intellij.psi.impl.cache.impl.id.IdIndexEntry
import org.jetbrains.kotlin.com.intellij.psi.search.GlobalSearchScope

internal class LiveIdWordCandidates private constructor(
    private val files: List<VirtualFile>,
    private val postings: LongArray,
    val postingCount: Int,
) {
  companion object {
    const val MAX_POSTINGS = 1_048_576
    const val MAX_FILES = 65_536
    private const val MASK_BITS = 16
    private const val MASK_LIMIT = 0xffff
    private const val WORD_BITS = 32
  }

  class Builder {
    private val files = ArrayList<VirtualFile>()
    private var postings: LongArray? = LongArray(4096)
    private var size = 0

    fun add(file: VirtualFile, masks: Map<IdIndexEntry, Int>) {
      var data = postings ?: return
      if (masks.isEmpty()) return
      if (files.size == MAX_FILES || masks.size > MAX_POSTINGS - size) {
        discard()
        return
      }
      val end = size + masks.size
      if (end > data.size) {
        data = data.copyOf(maxOf(end, data.size * 2).coerceAtMost(MAX_POSTINGS))
        postings = data
      }
      val target = data
      val fileBits = files.size.toLong() shl MASK_BITS
      val append = IdEntryToScopeMap.BiIntConsumer { hash, mask ->
        if ((size and 255) == 0) ProgressManager.checkCanceled()
        if (mask !in 0..MASK_LIMIT) false
        else {
          target[size++] = (hash.toLong() shl WORD_BITS) or fileBits or mask.toLong()
          true
        }
      }
      if (masks is IdEntryToScopeMap) masks.forEach(append)
      else for ((entry, mask) in masks) {
        if (!append.consume(entry.wordHashCode, mask)) break
      }
      if (size == end) files.add(file) else discard()
    }

    private fun discard() {
      postings = null
      files.clear()
    }

    fun finish(): LiveIdWordCandidates? {
      val data = postings ?: return null
      return LiveIdWordCandidates(files, data.copyOf(size), size)
    }
  }

  private class Range(val entry: IdIndexEntry, val word: Long, val start: Int, val end: Int)
  private var sorted = false

  @Synchronized
  fun sortIfNeeded(): Boolean {
    if (sorted) return false
    ProgressManager.checkCanceled()
    Arrays.sort(postings, 0, postingCount)
    ProgressManager.checkCanceled()
    sorted = true
    return true
  }

  fun processAll(
      keys: Set<IdIndexEntry>,
      scope: GlobalSearchScope,
      excludedFiles: Set<VirtualFile> = emptySet(),
      processor: (VirtualFile, Map<IdIndexEntry, Int>) -> Boolean,
  ): Boolean {
    val ranges = keys.map { entry ->
      val hash = entry.wordHashCode
      val word = hash.toLong() shl WORD_BITS
      val start = lowerBound(0, postingCount, word)
      val end = if (hash == Int.MAX_VALUE) postingCount else lowerBound(start, postingCount, (hash.toLong() + 1) shl WORD_BITS)
      Range(entry, word, start, end)
    }
    val seed = ranges.minBy { it.end - it.start }
    val others = ranges.filter { it !== seed }
    nextFile@ for (index in seed.start until seed.end) {
      ProgressManager.checkCanceled()
      val packed = postings[index].toInt()
      val fileId = packed ushr MASK_BITS
      val file = files[fileId]
      if (file in excludedFiles || !file.isValid || !scope.contains(file)) continue
      val seedMask = packed and MASK_LIMIT
      val masks = if (others.isEmpty()) mapOf(seed.entry to seedMask) else {
        val found = HashMap<IdIndexEntry, Int>(ranges.size)
        found[seed.entry] = seedMask
        val fileBits = fileId.toLong() shl MASK_BITS
        for (range in others) {
          val at = lowerBound(range.start, range.end, range.word or fileBits)
          if (at == range.end || (postings[at].toInt() ushr MASK_BITS) != fileId) continue@nextFile
          found[range.entry] = postings[at].toInt() and MASK_LIMIT
        }
        found
      }
      if (!processor(file, masks)) return false
    }
    return true
  }

  private fun lowerBound(from: Int, to: Int, key: Long): Int {
    var low = from
    var high = to
    while (low < high) {
      val middle = (low + high) ushr 1
      if (postings[middle] < key) low = middle + 1 else high = middle
    }
    return low
  }
}
