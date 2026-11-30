package com.tom.rv2ide.language.services.kotlin.backend.analysis.live

import java.nio.file.Path
import org.jetbrains.kotlin.com.intellij.lang.LanguageUtil
import org.jetbrains.kotlin.com.intellij.openapi.fileTypes.LanguageFileType
import org.jetbrains.kotlin.com.intellij.openapi.project.Project
import org.jetbrains.kotlin.com.intellij.openapi.vfs.VirtualFile
import org.jetbrains.kotlin.com.intellij.openapi.vfs.VirtualFileManager
import org.jetbrains.kotlin.com.intellij.psi.PsiFile
import org.jetbrains.kotlin.com.intellij.psi.PsiFileFactory
import org.jetbrains.kotlin.com.intellij.psi.impl.PsiFileFactoryImpl
import org.jetbrains.kotlin.com.intellij.testFramework.LightVirtualFile

internal class LiveSourceVirtualFile(
    path: Path,
    fileType: LanguageFileType,
    content: CharSequence,
    stamp: Long,
) : LightVirtualFile(path.fileName.toString(), fileType, content, stamp) {
  private val sourceDirectory = VirtualFileManager.getInstance().findFileByNioPath(path.toAbsolutePath().parent)

  override fun getParent(): VirtualFile? = sourceDirectory
}

internal fun createLiveSourcePsiFile(
    project: Project,
    path: Path,
    fileType: LanguageFileType,
    content: CharSequence,
    stamp: Long,
): PsiFile {
  val file = LiveSourceVirtualFile(path, fileType, content, stamp)
  val language = requireNotNull(LanguageUtil.getLanguageForPsi(project, file, fileType))
  val factory = PsiFileFactory.getInstance(project) as PsiFileFactoryImpl
  return requireNotNull(factory.trySetupPsiForFile(file, language, true, true)).also { it.liveBackingPath = path }
}
