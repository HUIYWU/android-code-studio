package com.tom.rv2ide.language.services.kotlin.backend.analysis.registrar

import com.tom.rv2ide.language.services.kotlin.backend.analysis.environment.analysisRead
import com.tom.rv2ide.language.services.kotlin.backend.analysis.live.LiveSourceFileIndex
import org.jetbrains.kotlin.com.intellij.openapi.application.QueryExecutorBase
import org.jetbrains.kotlin.com.intellij.openapi.progress.ProgressManager
import org.jetbrains.kotlin.com.intellij.psi.PsiElement
import org.jetbrains.kotlin.com.intellij.psi.PsiJavaFile
import org.jetbrains.kotlin.com.intellij.psi.PsiMethod
import org.jetbrains.kotlin.com.intellij.psi.PsiModifier
import org.jetbrains.kotlin.com.intellij.psi.PsiReference
import org.jetbrains.kotlin.com.intellij.psi.search.GlobalSearchScope
import org.jetbrains.kotlin.com.intellij.psi.search.LocalSearchScope
import org.jetbrains.kotlin.com.intellij.psi.search.searches.ReferencesSearch
import org.jetbrains.kotlin.com.intellij.psi.util.PsiTreeUtil
import org.jetbrains.kotlin.com.intellij.util.Processor
import org.jetbrains.kotlin.idea.references.KtSimpleNameReference
import org.jetbrains.kotlin.psi.KtDotQualifiedExpression
import org.jetbrains.kotlin.psi.KtFile
import org.jetbrains.kotlin.psi.KtImportAlias
import org.jetbrains.kotlin.psi.KtNameReferenceExpression

internal class LiveKotlinMethodImportAliasSearcher : QueryExecutorBase<PsiReference, ReferencesSearch.SearchParameters>(true) {
  override fun processQuery(parameters: ReferencesSearch.SearchParameters, consumer: Processor<in PsiReference>) {
    val method = parameters.elementToSearch as? PsiMethod ?: return
    if (method.isConstructor || !method.hasModifierProperty(PsiModifier.STATIC) || method.containingFile !is PsiJavaFile) return
    val project = method.project
    val index = project.getService(LiveSourceFileIndex::class.java) ?: return
    project.analysisRead {
      when (val scope = parameters.effectiveSearchScope) {
        is GlobalSearchScope -> index.processImportAliasFiles(method.name, scope) { file ->
          processInScope(method, file, file, consumer)
        }
        is LocalSearchScope -> {
          for (root in scope.scope) {
            ProgressManager.checkCanceled()
            val file = root.containingFile as? KtFile ?: continue
            if (!processInScope(method, file, root, consumer)) break
          }
        }
        else -> error("Unsupported reference search scope: ${scope.javaClass.name}")
      }
    }
  }

  private fun processInScope(method: PsiMethod, file: KtFile, root: PsiElement, consumer: Processor<in PsiReference>): Boolean {
    val methodName = method.name
    val aliases = HashMap<String, MutableList<KtImportAlias>>()
    for (directive in file.importDirectives) {
      ProgressManager.checkCanceled()
      val alias = directive.alias ?: continue
      val name = alias.name ?: continue
      if (name.isEmpty() || name == methodName) continue
      val imported = (directive.importedReference as? KtDotQualifiedExpression)?.selectorExpression as? KtNameReferenceExpression
          ?: continue
      if (imported.getReferencedName() != methodName || imported.references.none { it is KtSimpleNameReference && it.isReferenceTo(method) }) continue
      aliases.getOrPut(name) { ArrayList(1) }.add(alias)
    }
    if (aliases.isEmpty()) return true
    return PsiTreeUtil.processElements(root, KtNameReferenceExpression::class.java) { expression ->
      ProgressManager.checkCanceled()
      val matchingAliases = aliases[expression.getReferencedName()] ?: return@processElements true
      expression.references.all { reference ->
        reference !is KtSimpleNameReference ||
            !reference.isReferenceTo(method) ||
            matchingAliases.none { reference.isReferenceTo(it) } ||
            consumer.process(reference)
      }
    }
  }
}
