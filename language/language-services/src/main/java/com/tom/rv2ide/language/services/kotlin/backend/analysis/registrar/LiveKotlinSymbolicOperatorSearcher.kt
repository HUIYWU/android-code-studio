package com.tom.rv2ide.language.services.kotlin.backend.analysis.registrar

import com.siyeh.ig.psiutils.MethodUtils
import com.tom.rv2ide.language.services.kotlin.backend.analysis.environment.analysisRead
import com.tom.rv2ide.language.services.kotlin.backend.analysis.live.KotlinSymbolicOperators
import com.tom.rv2ide.language.services.kotlin.backend.analysis.live.LiveSourceFileIndex
import org.jetbrains.kotlin.analysis.api.analyze
import org.jetbrains.kotlin.analysis.api.components.resolveToCall
import org.jetbrains.kotlin.analysis.api.resolution.KaCompoundArrayAccessCall
import org.jetbrains.kotlin.analysis.api.resolution.successfulCallOrNull
import org.jetbrains.kotlin.com.intellij.openapi.application.QueryExecutorBase
import org.jetbrains.kotlin.com.intellij.openapi.progress.ProgressManager
import org.jetbrains.kotlin.com.intellij.psi.PsiArrayType
import org.jetbrains.kotlin.com.intellij.psi.PsiClassType
import org.jetbrains.kotlin.com.intellij.psi.PsiElement
import org.jetbrains.kotlin.com.intellij.psi.PsiJavaFile
import org.jetbrains.kotlin.com.intellij.psi.PsiMethod
import org.jetbrains.kotlin.com.intellij.psi.PsiModifier
import org.jetbrains.kotlin.com.intellij.psi.PsiReference
import org.jetbrains.kotlin.com.intellij.psi.PsiReferenceBase
import org.jetbrains.kotlin.com.intellij.psi.PsiTypeParameter
import org.jetbrains.kotlin.com.intellij.psi.search.GlobalSearchScope
import org.jetbrains.kotlin.com.intellij.psi.search.LocalSearchScope
import org.jetbrains.kotlin.com.intellij.psi.search.searches.MethodReferencesSearch
import org.jetbrains.kotlin.com.intellij.psi.util.PsiTreeUtil
import org.jetbrains.kotlin.com.intellij.psi.util.PsiUtil
import org.jetbrains.kotlin.com.intellij.util.Processor
import org.jetbrains.kotlin.idea.references.KtArrayAccessReference
import org.jetbrains.kotlin.idea.references.KtDestructuringDeclarationReference
import org.jetbrains.kotlin.idea.references.KtForLoopInReference
import org.jetbrains.kotlin.idea.references.KtInvokeFunctionReference
import org.jetbrains.kotlin.idea.references.KtPropertyDelegationMethodsReference
import org.jetbrains.kotlin.idea.references.KtSimpleNameReference
import org.jetbrains.kotlin.idea.references.readWriteAccessWithFullExpression
import org.jetbrains.kotlin.psi.KtArrayAccessExpression
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtDestructuringDeclaration
import org.jetbrains.kotlin.psi.KtDestructuringDeclarationEntry
import org.jetbrains.kotlin.psi.KtFile
import org.jetbrains.kotlin.psi.KtForExpression
import org.jetbrains.kotlin.psi.KtNamedFunction
import org.jetbrains.kotlin.psi.KtOperationReferenceExpression
import org.jetbrains.kotlin.psi.KtPropertyDelegate
import org.jetbrains.kotlin.util.OperatorNameConventions

internal class LiveKotlinSymbolicOperatorSearcher : QueryExecutorBase<PsiReference, MethodReferencesSearch.SearchParameters>(true) {
  override fun processQuery(parameters: MethodReferencesSearch.SearchParameters, consumer: Processor<in PsiReference>) {
    val method = parameters.method
    val name = method.name
    val componentIndex = KotlinSymbolicOperators.componentIndex(name)
    val keys = if (componentIndex != null) KotlinSymbolicOperators.destructuringKeys else KotlinSymbolicOperators.keysByMethodName[name] ?: return
    if (method.isConstructor || method.containingFile !is PsiJavaFile || method.hasModifierProperty(PsiModifier.STATIC)) return
    if (name == OperatorNameConventions.EQUALS.asString() && !MethodUtils.isEquals(method)) return
    val singleKey = keys.singleOrNull()
    val isIndexedAccess = singleKey == KotlinSymbolicOperators.INDEXED_ACCESS_KEY
    val isIndexedWrite = name == OperatorNameConventions.SET.asString()
    val isInvoke = singleKey == KotlinSymbolicOperators.INVOKE_KEY
    val isIteration = singleKey == KotlinSymbolicOperators.ITERATION_KEY
    val isDelegation = singleKey == KotlinSymbolicOperators.DELEGATION_KEY
    val invokeArgumentLimit = if (isInvoke && !method.isVarArgs) method.parameterList.parametersCount else Int.MAX_VALUE
    val project = method.project
    val index = project.getService(LiveSourceFileIndex::class.java) ?: return
    val searchOverrides = !isIndexedWrite && PsiUtil.canBeOverridden(method)
    project.analysisRead {
      val searchVarargOverrides = isInvoke && searchOverrides && invokeArgumentLimit != Int.MAX_VALUE &&
          method.parameterList.parameters.any { parameter ->
            val type = parameter.type
            type is PsiArrayType || (type is PsiClassType && type.resolve() is PsiTypeParameter)
          }
      when (val scope = parameters.effectiveSearchScope) {
        is GlobalSearchScope -> index.processOperatorSites(keys, scope) { file, key, offsets ->
          for (offset in offsets) {
            ProgressManager.checkCanceled()
            val leaf = file.findElementAt(offset)
            val reference = when (key) {
              KotlinSymbolicOperators.INDEXED_ACCESS_KEY -> {
                val access = leaf?.parent?.parent as? KtArrayAccessExpression
                check(access != null && access.leftBracket === leaf) {
                  "Indexed access disagrees with PSI at ${file.name}:$offset"
                }
                indexedReference(access, method, isIndexedWrite)
              }
              KotlinSymbolicOperators.INVOKE_KEY -> {
                val call = PsiTreeUtil.getParentOfType(leaf, KtCallExpression::class.java, true)
                check(call != null && KotlinSymbolicOperators.invokeOffset(call) == offset) {
                  "Invoke index disagrees with PSI at ${file.name}:$offset"
                }
                if (!processInvokeReference(call, method, consumer, invokeArgumentLimit, searchOverrides, searchVarargOverrides)) {
                  return@processOperatorSites false
                }
                continue
              }
              KotlinSymbolicOperators.ITERATION_KEY -> {
                val loop = leaf?.parent as? KtForExpression
                check(loop != null && loop.inKeyword === leaf) {
                  "Iteration index disagrees with PSI at ${file.name}:$offset"
                }
                iterationReference(loop)
              }
              KotlinSymbolicOperators.DESTRUCTURING_KEY -> {
                val declaration = leaf?.parent as? KtDestructuringDeclaration
                check(declaration != null && declaration.lPar === leaf) {
                  "Destructuring index disagrees with PSI at ${file.name}:$offset"
                }
                destructuringReference(declaration, checkNotNull(componentIndex))
              }
              KotlinSymbolicOperators.DELEGATION_KEY -> {
                val delegate = leaf?.parent as? KtPropertyDelegate
                check(delegate != null && delegate.byKeywordNode.psi === leaf) {
                  "Delegation index disagrees with PSI at ${file.name}:$offset"
                }
                delegationReference(delegate)
              }
              else -> {
                val operation = leaf?.parent as? KtOperationReferenceExpression
                check(operation != null && KotlinSymbolicOperators.indexKey(operation) == key) {
                  "Operator index disagrees with PSI at ${file.name}:$offset ($key)"
                }
                operation.references.first { it is KtSimpleNameReference }
              }
            }
            if (!processReference(reference, method, consumer, searchOverrides)) return@processOperatorSites false
          }
          true
        }
        is LocalSearchScope -> {
          for (root in scope.scope) {
            ProgressManager.checkCanceled()
            if (root.containingFile !is KtFile) continue
            val complete = when {
              isIndexedAccess -> PsiTreeUtil.processElements(root, KtArrayAccessExpression::class.java) { access ->
                ProgressManager.checkCanceled()
                processReference(indexedReference(access, method, isIndexedWrite), method, consumer, searchOverrides)
              }
              isInvoke -> PsiTreeUtil.processElements(root, KtCallExpression::class.java) { call ->
                ProgressManager.checkCanceled()
                KotlinSymbolicOperators.invokeOffset(call) == null ||
                    processInvokeReference(call, method, consumer, invokeArgumentLimit, searchOverrides, searchVarargOverrides)
              }
              isIteration -> PsiTreeUtil.processElements(root, KtForExpression::class.java) { loop ->
                ProgressManager.checkCanceled()
                loop.inKeyword == null || processReference(iterationReference(loop), method, consumer)
              }
              isDelegation -> PsiTreeUtil.processElements(root, KtPropertyDelegate::class.java) { delegate ->
                ProgressManager.checkCanceled()
                processReference(delegationReference(delegate), method, consumer)
              }
              componentIndex != null -> processDestructuringInScope(root, componentIndex, method, consumer)
              else -> PsiTreeUtil.processElements(root, KtOperationReferenceExpression::class.java) { operation ->
                ProgressManager.checkCanceled()
                val key = KotlinSymbolicOperators.indexKey(operation) ?: return@processElements true
                key !in keys || processReference(operation.references.first { it is KtSimpleNameReference }, method, consumer, searchOverrides)
              }
            }
            if (!complete) break
          }
        }
        else -> error("Unsupported method search scope: ${scope.javaClass.name}")
      }
    }
  }

  private fun processDestructuringInScope(
      root: PsiElement,
      componentIndex: Int,
      method: PsiMethod,
      consumer: Processor<in PsiReference>,
  ): Boolean {
    if (root is KtDestructuringDeclarationEntry) {
      val reference = destructuringReference(root.parent as KtDestructuringDeclaration, componentIndex, root)
      if (!processReference(reference, method, consumer)) return false
    }
    return PsiTreeUtil.processElements(root, KtDestructuringDeclaration::class.java) { declaration ->
      ProgressManager.checkCanceled()
      processReference(destructuringReference(declaration, componentIndex), method, consumer)
    }
  }

  private fun destructuringReference(
      declaration: KtDestructuringDeclaration,
      componentIndex: Int,
      scopeEntry: KtDestructuringDeclarationEntry? = null,
  ): PsiReference? {
    val entryType = KtDestructuringDeclarationEntry::class.java
    var entry = PsiTreeUtil.getChildOfType(declaration, entryType) ?: return null
    for (index in 1 until componentIndex) {
      entry = PsiTreeUtil.getNextSiblingOfType(entry, entryType) ?: return null
    }
    if (scopeEntry != null && entry !== scopeEntry || entry.nameIdentifier?.textMatches("_") == true) return null
    return entry.references.first { it is KtDestructuringDeclarationReference }
  }

  private fun iterationReference(loop: KtForExpression): PsiReference =
      loop.references.first { it is KtForLoopInReference }

  private fun delegationReference(delegate: KtPropertyDelegate): PsiReference =
      delegate.references.first { it is KtPropertyDelegationMethodsReference }

  private fun processInvokeReference(
      call: KtCallExpression,
      method: PsiMethod,
      consumer: Processor<in PsiReference>,
      argumentLimit: Int,
      searchOverrides: Boolean,
      searchVarargOverrides: Boolean,
  ): Boolean {
    val withinJavaArity = if (argumentLimit == Int.MAX_VALUE) true else {
      val positionalCount = call.valueArgumentList?.arguments?.size ?: 0
      positionalCount <= argumentLimit && call.lambdaArguments.size <= argumentLimit - positionalCount
    }
    if (!withinJavaArity && !searchVarargOverrides) return true
    val reference = call.references.first { it is KtInvokeFunctionReference }
    if (withinJavaArity && reference.isReferenceTo(method)) return consumer.process(reference)
    if (!searchOverrides) return true
    val declaration = reference.resolve() as? KtNamedFunction ?: return true
    if (!withinJavaArity && declaration.valueParameters.none { it.isVarArg }) return true
    return processKotlinOverrideReference(reference, declaration, method, consumer)
  }

  private fun indexedReference(access: KtArrayAccessExpression, method: PsiMethod, write: Boolean): PsiReference? {
    val (mode, fullExpression) = access.readWriteAccessWithFullExpression(useResolveForReadWrite = false)
    if (write && !mode.isWrite || !write && !mode.isRead) return null
    if (write && mode.isRead) {
      val setter = analyze(fullExpression) {
        val call = fullExpression.resolveToCall()?.successfulCallOrNull<KaCompoundArrayAccessCall>()
        call?.setterCall?.partiallyAppliedSymbol?.signature?.symbol?.psi as? PsiMethod
      } ?: return null
      if (!method.manager.areElementsEquivalent(method, setter)) return null
      val reference = access.references.first { it is KtArrayAccessReference }
      return PsiReferenceBase.createSelfReference(access, reference.rangeInElement, setter)
    }
    return access.references.first { it is KtArrayAccessReference }
  }

  private fun processReference(
      reference: PsiReference?,
      method: PsiMethod,
      consumer: Processor<in PsiReference>,
      searchOverrides: Boolean = false,
  ): Boolean {
    if (reference == null) return true
    if (reference.isReferenceTo(method)) return consumer.process(reference)
    if (!searchOverrides || (reference !is KtSimpleNameReference && reference !is KtArrayAccessReference)) return true
    val declaration = reference.resolve() as? KtNamedFunction ?: return true
    return processKotlinOverrideReference(reference, declaration, method, consumer)
  }
}
