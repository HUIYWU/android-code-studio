package com.tom.rv2ide.language.services.kotlin.backend.analysis.registrar

import org.jetbrains.kotlin.com.intellij.ide.scratch.RootType
import org.jetbrains.kotlin.com.intellij.ide.scratch.ScratchFileService
import org.jetbrains.kotlin.com.intellij.lang.Language
import org.jetbrains.kotlin.com.intellij.lang.PerFileMappings
import org.jetbrains.kotlin.com.intellij.openapi.application.PathManager
import org.jetbrains.kotlin.com.intellij.openapi.util.io.FileUtil
import org.jetbrains.kotlin.com.intellij.openapi.vfs.StandardFileSystems
import org.jetbrains.kotlin.com.intellij.openapi.vfs.VfsUtilCore
import org.jetbrains.kotlin.com.intellij.openapi.vfs.VirtualFile
import org.jetbrains.kotlin.com.intellij.psi.search.impl.VirtualFileEnumeration

internal class LiveScratchFileService : ScratchFileService() {
  override fun getRootPath(rootType: RootType): String {
    val path = System.getProperty("${PathManager.PROPERTY_SCRATCH_PATH}/${rootType.id}")?.removeSurrounding("\"")
        ?: "${PathManager.getScratchPath()}/${rootType.id}"
    return FileUtil.toSystemIndependentName(path)
  }

  override fun getVirtualFile(rootType: RootType): VirtualFile? =
      StandardFileSystems.local().findFileByPath(getRootPath(rootType))

  override fun getRootType(file: VirtualFile?): RootType? {
    if (file == null || !file.isInLocalFileSystem) return null
    val directory = if (file.isDirectory) file else file.parent ?: return null
    return RootType.getAllRootTypes().lastOrNull { type ->
      val root = getVirtualFile(type)
      root != null && VfsUtilCore.isAncestor(root, directory, false)
    }
  }

  override fun findFile(rootType: RootType, pathName: String, option: ScratchFileService.Option): VirtualFile =
      throw UnsupportedOperationException("Analysis scratch service supports root lookup only")

  override fun getScratchesMapping(): PerFileMappings<Language> =
      throw UnsupportedOperationException("Analysis scratch service does not manage language mappings")

  override fun extractFileEnumeration(): VirtualFileEnumeration? = null
}
