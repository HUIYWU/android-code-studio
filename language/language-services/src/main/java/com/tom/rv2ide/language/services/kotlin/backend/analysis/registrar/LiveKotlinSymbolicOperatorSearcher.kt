package com.tom.rv2ide.language.services.kotlin.backend.analysis.registrar

import com.tom.rv2ide.language.services.kotlin.backend.analysis.environment.analysisRead
import com.tom.rv2ide.language.services.kotlin.backend.analysis.live.KotlinSymbolicOperators
import com.tom.rv2ide.language.services.kotlin.backend.analysis.live.LiveSourceFileIndex
import org.jetbrains.kotlin.com.intellij.openapi.application.QueryExecutorBase
import org.jetbrains.kotlin.com.intellij.openapi.progress.ProgressManager
import org.jetbrains.kotlin.com.intellij.psi.PsiJavaFile
import org.jetbrains.kotlin.com.intellij.psi.PsiMethod
import org.jetbrains.kotlin.com.intellij.psi.PsiModifier
import org.jetbrains.kotlin.com.intellij.psi.PsiReference
import org.jetbrains.kotlin.com.intellij.psi.search.GlobalSearchScope
import org.jetbrains.kotlin.com.intellij.psi.search.LocalSearchScope
import org.jetbrains.kotlin.com.intellij.psi.search.searches.MethodReferencesSearch
import org.jetbrains.kotlin.com.intellij.psi.util.PsiTreeUtil
import org.jetbrains.kotlin.com.intellij.util.Processor
import org.jetbrains.kotlin.idea.references.KtSimpleNameReference
import org.jetbrains.kotlin.psi.KtFile
import org.jetbrains.kotlin.psi.KtOperationReferenceExpression

internal class LiveKotlinSymbolicOperatorSearcher : QueryExecutorBase<PsiReference, MethodReferencesSearch.SearchParameters>(true) {
  override fun processQuery(parameters: MethodReferencesSearch.SearchParameters, consumer: Processor<in PsiReference>) {
    val method = parameters.method
    val keys = KotlinSymbolicOperators.keysByMethodName[method.name] ?: return
    if (method.isConstructor || method.containingFile !is PsiJavaFile || method.hasModifierProperty(PsiModifier.STATIC)) return
    val project = method.project
    val index = project.getService(LiveSourceFileIndex::class.java) ?: return
    project.analysisRead {
      when (val scope = parameters.effectiveSearchScope) {
        is GlobalSearchScope -> index.processOperatorSites(keys, scope) { file, key, offsets ->
          for (offset in offsets) {
            ProgressManager.checkCanceled()
            val operation = file.findElementAt(offset)?.parent as? KtOperationReferenceExpression
            check(operation != null && KotlinSymbolicOperators.indexKey(operation) == key) {
              "Operator index disagrees with PSI at ${file.name}:$offset ($key)"
            }
            if (!processReference(operation, method, consumer)) return@processOperatorSites false
          }
          true
        }
        is LocalSearchScope -> {
          for (root in scope.scope) {
            ProgressManager.checkCanceled()
            if (root.containingFile !is KtFile) continue
            val complete = PsiTreeUtil.processElements(root, KtOperationReferenceExpression::class.java) { operation ->
              ProgressManager.checkCanceled()
              val key = KotlinSymbolicOperators.indexKey(operation) ?: return@processElements true
              key !in keys || processReference(operation, method, consumer)
            }
            if (!complete) break
          }
        }
        else -> error("Unsupported method search scope: ${scope.javaClass.name}")
      }
    }
  }

  private fun processReference(operation: KtOperationReferenceExpression, method: PsiMethod, consumer: Processor<in PsiReference>): Boolean {
    val reference = operation.references.first { it is KtSimpleNameReference }
    return !reference.isReferenceTo(method) || consumer.process(reference)
  }
}
