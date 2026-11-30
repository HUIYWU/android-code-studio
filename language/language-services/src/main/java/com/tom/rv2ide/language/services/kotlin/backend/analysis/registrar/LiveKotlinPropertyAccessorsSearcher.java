package com.tom.rv2ide.language.services.kotlin.backend.analysis.registrar;

import java.util.Collection;
import java.util.Collections;
import org.jetbrains.kotlin.asJava.LightClassUtilsKt;
import org.jetbrains.kotlin.com.intellij.openapi.application.QueryExecutorBase;
import org.jetbrains.kotlin.com.intellij.psi.PsiMethod;
import org.jetbrains.kotlin.com.intellij.psi.PsiNamedElement;
import org.jetbrains.kotlin.com.intellij.psi.PsiReference;
import org.jetbrains.kotlin.com.intellij.psi.search.GlobalSearchScope;
import org.jetbrains.kotlin.com.intellij.psi.search.LocalSearchScope;
import org.jetbrains.kotlin.com.intellij.psi.search.SearchRequestCollector;
import org.jetbrains.kotlin.com.intellij.psi.search.SearchScope;
import org.jetbrains.kotlin.com.intellij.psi.search.UsageSearchContext;
import org.jetbrains.kotlin.com.intellij.psi.search.searches.MethodReferencesSearch;
import org.jetbrains.kotlin.com.intellij.util.Processor;
import org.jetbrains.kotlin.idea.KotlinFileType;
import org.jetbrains.kotlin.name.Name;
import org.jetbrains.kotlin.psi.KtProperty;

final class LiveKotlinPropertyAccessorsSearcher
    extends QueryExecutorBase<PsiReference, MethodReferencesSearch.SearchParameters> {
  LiveKotlinPropertyAccessorsSearcher() {
    super(true);
  }

  @Override
  public void processQuery(MethodReferencesSearch.SearchParameters parameters, Processor<? super PsiReference> consumer) {
    PsiMethod method = parameters.getMethod();
    Collection<Name> names = propertyNames(method);
    if (names.isEmpty()) return;
    SearchScope scope = parameters.getEffectiveSearchScope();
    if (scope instanceof GlobalSearchScope) {
      scope = GlobalSearchScope.getScopeRestrictedByFileTypes((GlobalSearchScope) scope, KotlinFileType.INSTANCE);
    } else if (scope instanceof LocalSearchScope) {
      scope = LocalSearchScope.getScopeRestrictedByFileTypes((LocalSearchScope) scope, KotlinFileType.INSTANCE);
    }
    if (SearchScope.isEmptyScope(scope)) return;
    SearchRequestCollector optimizer = parameters.getOptimizer();
    for (Name name : names) {
      optimizer.searchWord(name.asString(), scope, UsageSearchContext.IN_CODE, true, method);
    }
  }

  private static Collection<Name> propertyNames(PsiMethod method) {
    PsiNamedElement origin = LightClassUtilsKt.getNamedUnwrappedElement(method);
    if (!(origin instanceof KtProperty)) return LightClassUtilsKt.getSyntheticAccessors(method);
    Name name = ((KtProperty) origin).getNameAsName();
    return name == null ? Collections.emptyList() : Collections.singletonList(name);
  }
}
