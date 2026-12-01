package com.tom.rv2ide.language.services.kotlin.backend.analysis.registrar

import com.tom.rv2ide.language.services.kotlin.backend.analysis.environment.analysisRead
import org.jetbrains.kotlin.com.intellij.ide.scratch.ScratchUtil
import org.jetbrains.kotlin.com.intellij.openapi.application.ApplicationManager
import org.jetbrains.kotlin.com.intellij.openapi.application.QueryExecutorBase
import org.jetbrains.kotlin.com.intellij.openapi.fileEditor.FileEditorManager
import org.jetbrains.kotlin.com.intellij.openapi.progress.ProgressManager
import org.jetbrains.kotlin.com.intellij.psi.PsiCodeFragment
import org.jetbrains.kotlin.com.intellij.psi.PsiManager
import org.jetbrains.kotlin.com.intellij.psi.PsiReference
import org.jetbrains.kotlin.com.intellij.psi.impl.search.NonPhysicalReferenceSearcher
import org.jetbrains.kotlin.com.intellij.psi.search.GlobalSearchScope
import org.jetbrains.kotlin.com.intellij.psi.search.LocalSearchScope
import org.jetbrains.kotlin.com.intellij.psi.search.SearchScope
import org.jetbrains.kotlin.com.intellij.psi.search.searches.ReferencesSearch
import org.jetbrains.kotlin.com.intellij.testFramework.TestModeFlags
import org.jetbrains.kotlin.com.intellij.util.Processor
import org.jetbrains.kotlin.com.intellij.util.indexing.FileBasedIndex

internal class LiveNonIndexedReferenceSearcher : QueryExecutorBase<PsiReference, ReferencesSearch.SearchParameters>(true) {
  override fun processQuery(parameters: ReferencesSearch.SearchParameters, consumer: Processor<in PsiReference>) {
    if (ApplicationManager.getApplication().isUnitTestMode && !TestModeFlags.`is`(NonPhysicalReferenceSearcher.ENABLE_IN_TESTS)) return
    val project = parameters.project
    if (!project.isInitialized) return
    project.analysisRead {
      val scope = parameters.effectiveSearchScope as? GlobalSearchScope ?: return@analysisRead
      if (SearchScope.isEmptyScope(scope)) return@analysisRead
      val index = FileBasedIndex.getInstance() as LiveFileBasedIndex
      val psiManager = PsiManager.getInstance(project)
      for (file in FileEditorManager.getInstance(project).openFiles) {
        ProgressManager.checkCanceled()
        if (!file.isValid || file.fileType.isBinary || !scope.contains(file)) continue
        if (index.coversActiveIdSearch(project, file)) continue
        val psi = psiManager.findFile(file) ?: continue
        if ((!psi.viewProvider.isPhysical && psi !is PsiCodeFragment) || ScratchUtil.isScratch(file)) {
          ReferencesSearch.searchOptimized(parameters.elementToSearch, LocalSearchScope(psi), true, parameters.optimizer, consumer)
        }
      }
    }
  }
}
