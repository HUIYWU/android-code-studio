package com.tom.rv2ide.language.services.kotlin.backend.analysis.registrar

import com.tom.rv2ide.language.services.kotlin.backend.analysis.environment.analysisRead
import com.tom.rv2ide.language.services.kotlin.backend.analysis.live.LiveSourceFileIndex
import org.jetbrains.kotlin.analysis.api.analyze
import org.jetbrains.kotlin.com.intellij.openapi.progress.ProgressManager
import org.jetbrains.kotlin.com.intellij.psi.PsiClass
import org.jetbrains.kotlin.com.intellij.psi.PsiElement
import org.jetbrains.kotlin.com.intellij.psi.PsiJavaFile
import org.jetbrains.kotlin.com.intellij.psi.PsiMethod
import org.jetbrains.kotlin.com.intellij.psi.PsiReference
import org.jetbrains.kotlin.com.intellij.psi.impl.search.MethodTextOccurrenceProcessor
import org.jetbrains.kotlin.com.intellij.psi.impl.search.MethodUsagesSearcher
import org.jetbrains.kotlin.com.intellij.psi.util.PsiUtil
import org.jetbrains.kotlin.com.intellij.util.Processor
import org.jetbrains.kotlin.idea.references.KtSimpleNameReference
import org.jetbrains.kotlin.lexer.KtTokens
import org.jetbrains.kotlin.psi.KtNamedFunction

internal class LiveMethodUsagesSearcher : MethodUsagesSearcher() {
  override fun getTextOccurrenceProcessor(
      methods: Array<out PsiMethod>,
      aClass: PsiClass,
      strictSignatureSearch: Boolean,
  ): MethodTextOccurrenceProcessor {
    if (aClass.containingFile !is PsiJavaFile ||
        methods.none { PsiUtil.canBeOverridden(it) } ||
        aClass.project.getService(LiveSourceFileIndex::class.java) == null) {
      return super.getTextOccurrenceProcessor(methods, aClass, strictSignatureSearch)
    }
    return object : MethodTextOccurrenceProcessor(aClass, strictSignatureSearch, *methods) {
      override fun processInexactReference(
          ref: PsiReference,
          refElement: PsiElement?,
          method: PsiMethod,
          consumer: Processor<in PsiReference>,
      ): Boolean {
        if (ref !is KtSimpleNameReference || refElement !is KtNamedFunction) {
          return super.processInexactReference(ref, refElement, method, consumer)
        }
        return processKotlinOverrideReference(ref, refElement, method, consumer)
      }
    }
  }
}

internal fun processKotlinOverrideReference(
    reference: PsiReference,
    declaration: KtNamedFunction,
    method: PsiMethod,
    consumer: Processor<in PsiReference>,
): Boolean {
  if (declaration.name != method.name || !declaration.hasModifier(KtTokens.OVERRIDE_KEYWORD)) return true
  return method.project.analysisRead {
    ProgressManager.checkCanceled()
    val overrides = analyze(declaration) {
      val manager = method.manager
      declaration.symbol.allOverriddenSymbols.any { symbol ->
        val base = symbol.psi as? PsiMethod ?: return@any false
        manager.areElementsEquivalent(method, base)
      }
    }
    !overrides || consumer.process(reference)
  }
}
