package com.tom.rv2ide.language.services.kotlin.backend.analysis.registrar;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;
import org.jetbrains.kotlin.com.intellij.openapi.application.ApplicationManager;
import org.jetbrains.kotlin.com.intellij.openapi.progress.ProgressManager;
import org.jetbrains.kotlin.com.intellij.openapi.project.Project;
import org.jetbrains.kotlin.com.intellij.openapi.util.Key;
import org.jetbrains.kotlin.com.intellij.openapi.vfs.VirtualFile;
import org.jetbrains.kotlin.com.intellij.openapi.vfs.VirtualFileWithId;
import org.jetbrains.kotlin.com.intellij.psi.PsiFile;
import org.jetbrains.kotlin.com.intellij.psi.util.CachedValue;
import org.jetbrains.kotlin.com.intellij.psi.util.CachedValueProvider;
import org.jetbrains.kotlin.com.intellij.psi.util.CachedValuesManager;
import org.jetbrains.kotlin.com.intellij.util.NullableFunction;
import org.jetbrains.kotlin.com.intellij.util.gist.GistManager;
import org.jetbrains.kotlin.com.intellij.util.gist.PsiFileGist;
import org.jetbrains.kotlin.com.intellij.util.gist.VirtualFileGist;
import org.jetbrains.kotlin.com.intellij.util.io.DataExternalizer;

final class LiveCoreGistManager extends GistManager {
  private final Set<String> ids = ConcurrentHashMap.newKeySet();

  private void registerId(String id) {
    if (!ids.add(id)) throw new IllegalArgumentException("Duplicate gist: " + id);
  }

  @Override
  public <T> VirtualFileGist<T> newVirtualFileGist(String id, int version, DataExternalizer<T> externalizer,
      VirtualFileGist.GistCalculator<T> calculator) {
    registerId(id);
    return new VirtualFileGist<T>() {
      @Override
      public T getFileData(Project project, VirtualFile file) {
        checkCoreRead(file);
        return calculator.calcData(project, file);
      }

      @Override
      public Supplier<T> getUpToDateOrNull(Project project, VirtualFile file) {
        checkCoreRead(file);
        return null;
      }
    };
  }

  private static void checkCoreRead(VirtualFile file) {
    ApplicationManager.getApplication().assertReadAccessAllowed();
    ProgressManager.checkCanceled();
    if (file instanceof VirtualFileWithId) throw new UnsupportedOperationException("Persistent VFS gist storage is not installed");
  }

  @Override
  public <T> PsiFileGist<T> newPsiFileGist(String id, int version, DataExternalizer<T> externalizer,
      NullableFunction<? super PsiFile, ? extends T> calculator) {
    registerId(id);
    Key<CachedValue<T>> key = Key.create("acs.psi.gist." + id);
    return file -> {
      checkCoreRead(file.getViewProvider().getVirtualFile());
      return CachedValuesManager.getManager(file.getProject()).getCachedValue(file, key,
          () -> CachedValueProvider.Result.createSingleDependency(calculator.fun(file), file), false);
    };
  }

  @Override
  public void invalidateData() {
    throw new UnsupportedOperationException("Analysis gist-dependent cache invalidation is not installed");
  }

  @Override
  public void invalidateData(VirtualFile file) {
    throw new UnsupportedOperationException("Analysis gist-dependent cache invalidation is not installed: " + file);
  }
}
