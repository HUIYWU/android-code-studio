package org.jetbrains.kotlin.com.intellij.psi.impl;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import java.util.List;
import org.jetbrains.kotlin.com.intellij.lang.ASTNode;
import org.jetbrains.kotlin.com.intellij.openapi.editor.Document;
import org.jetbrains.kotlin.com.intellij.openapi.progress.ProgressIndicator;
import org.jetbrains.kotlin.com.intellij.openapi.util.ProperTextRange;
import org.jetbrains.kotlin.com.intellij.openapi.util.TextRange;
import org.jetbrains.kotlin.com.intellij.psi.PsiFile;

public final class LiveDocumentCommitAccess {
  private LiveDocumentCommitAccess() {}

  @Nullable
  public static ProperTextRange getChangedPsiRange(
      @NonNull PsiFile file,
      @NonNull Document document,
      @NonNull CharSequence oldDocumentText,
      @NonNull CharSequence newDocumentText) {
    return ChangedPsiRangeUtil.getChangedPsiRange(file, document, oldDocumentText, newDocumentText);
  }

  @NonNull
  public static List<BooleanRunnable> reparseChangedInjectedFragments(
      @NonNull PsiDocumentManagerBase manager,
      @NonNull Document document,
      @NonNull PsiFile file,
      @NonNull TextRange range,
      @NonNull ProgressIndicator indicator,
      @NonNull ASTNode oldRoot,
      @NonNull ASTNode newRoot) {
    return manager.reparseChangedInjectedFragments(document, file, range, indicator, oldRoot, newRoot);
  }

  public static boolean finishCommit(
      @NonNull PsiDocumentManagerBase manager,
      @NonNull Document document,
      @NonNull List<? extends BooleanRunnable> finishProcessors,
      @NonNull List<? extends BooleanRunnable> reparseInjectedProcessors,
      boolean synchronously,
      @NonNull Object reason) {
    return manager.finishCommit(document, finishProcessors, reparseInjectedProcessors, synchronously, reason);
  }
}