package com.tom.rv2ide.language.services.java;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import com.tom.rv2ide.language.services.kotlin.backend.analysis.environment.KotlinProjectEnvironmentBootstrap;
import java.io.File;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import org.jetbrains.kotlin.cli.common.CLIConfigurationKeys;
import org.jetbrains.kotlin.cli.jvm.compiler.KotlinCoreProjectEnvironment;
import org.jetbrains.kotlin.com.intellij.core.CoreApplicationEnvironment;
import org.jetbrains.kotlin.com.intellij.lang.ASTNode;
import org.jetbrains.kotlin.com.intellij.lang.java.JavaLanguage;
import org.jetbrains.kotlin.com.intellij.openapi.Disposable;
import org.jetbrains.kotlin.com.intellij.openapi.application.Application;
import org.jetbrains.kotlin.com.intellij.openapi.command.CommandProcessor;
import org.jetbrains.kotlin.com.intellij.openapi.editor.Document;
import org.jetbrains.kotlin.com.intellij.openapi.editor.impl.DocumentWriteAccessGuard;
import org.jetbrains.kotlin.com.intellij.openapi.fileEditor.FileDocumentManager;
import org.jetbrains.kotlin.com.intellij.openapi.progress.EmptyProgressIndicator;
import org.jetbrains.kotlin.com.intellij.openapi.progress.ProgressManager;
import org.jetbrains.kotlin.com.intellij.openapi.util.Disposer;
import org.jetbrains.kotlin.com.intellij.openapi.util.TextRange;
import org.jetbrains.kotlin.com.intellij.psi.PsiDocumentManager;
import org.jetbrains.kotlin.com.intellij.psi.PsiFile;
import org.jetbrains.kotlin.com.intellij.psi.PsiFileFactory;
import org.jetbrains.kotlin.com.intellij.psi.PsiManager;
import org.jetbrains.kotlin.com.intellij.psi.impl.BooleanRunnable;
import org.jetbrains.kotlin.com.intellij.psi.impl.ChangedPsiRangeUtil;
import org.jetbrains.kotlin.com.intellij.psi.impl.LiveDocumentCommitAccess;
import org.jetbrains.kotlin.com.intellij.psi.impl.PsiDocumentManagerBase;
import org.jetbrains.kotlin.com.intellij.psi.impl.PsiManagerImpl;
import org.jetbrains.kotlin.com.intellij.psi.impl.file.impl.FileManagerImpl;
import org.jetbrains.kotlin.com.intellij.util.ui.EDT;
import org.jetbrains.kotlin.config.CompilerConfiguration;
import org.junit.Test;
import org.junit.runner.RunWith;

@RunWith(AndroidJUnit4.class)
public class LiveDocumentCommitAccessInstrumentationTest {
  private static boolean isEdtOnBackgroundThread() {
    AtomicBoolean result = new AtomicBoolean(true);
    Thread thread = new Thread(() -> result.set(EDT.isCurrentThreadEdt()), "edt-check-background");
    thread.start();
    try {
      thread.join();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new AssertionError(e);
    }
    return result.get();
  }

  @Test
  public void accessesPackageMembersAndFinishesRevertedDocumentOnAndroid() {
    Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
    File home = new File(context.getFilesDir(), "kotlin-analysis");
    File config = new File(home, "config");
    File system = new File(home, "system");
    for (File directory : new File[]{home, config, system}) {
      assertTrue(directory.isDirectory() || directory.mkdirs());
    }
    System.setProperty("idea.home.path", home.getAbsolutePath());
    System.setProperty("idea.config.path", config.getAbsolutePath());
    System.setProperty("idea.system.path", system.getAbsolutePath());
    InstrumentationRegistry.getInstrumentation().runOnMainSync(() -> {
      Disposable disposable = Disposer.newDisposable("android-document-commit-access");
      try {
        CompilerConfiguration configuration = new CompilerConfiguration();
        configuration.put(CLIConfigurationKeys.INTELLIJ_PLUGIN_ROOT, context.getApplicationInfo().sourceDir);
        KotlinCoreProjectEnvironment environment = KotlinProjectEnvironmentBootstrap.INSTANCE.createProjectEnvironment(
            disposable, configuration);
        Application application = environment.getEnvironment().getApplication();
        assertTrue(application.isDispatchThread());
        assertTrue(EDT.isCurrentThreadEdt());
        assertFalse(isEdtOnBackgroundThread());
        assertSame(LiveDocumentCommitAccess.class.getClassLoader(), PsiDocumentManagerBase.class.getClassLoader());
        assertSame(LiveDocumentCommitAccess.class.getClassLoader(), ChangedPsiRangeUtil.class.getClassLoader());
        CoreApplicationEnvironment.registerExtensionPoint(
            application.getExtensionArea(), DocumentWriteAccessGuard.EP_NAME, DocumentWriteAccessGuard.class);
        application.runWriteAction(() -> {
          String text = "class AndroidCommitAccess { int value = 1; }";
          PsiFile file = PsiFileFactory.getInstance(environment.getProject()).createFileFromText(
              "AndroidCommitAccess.java", JavaLanguage.INSTANCE, text, true, false);
          FileManagerImpl files = (FileManagerImpl)((PsiManagerImpl)PsiManager.getInstance(environment.getProject()))
              .getFileManager();
          files.setViewProvider(file.getViewProvider().getVirtualFile(), file.getViewProvider());
          PsiDocumentManagerBase manager = (PsiDocumentManagerBase)PsiDocumentManager.getInstance(environment.getProject());
          Document document = FileDocumentManager.getInstance().getDocument(file.getViewProvider().getVirtualFile());
          assertNotNull(document);
          assertTrue(file.getViewProvider().isEventSystemEnabled());
          assertEquals(Collections.singletonList(file.getViewProvider()), manager.getCachedViewProviders(document));
          assertEquals(text, file.getText());
          manager.disableBackgroundCommit(disposable);
          document.addDocumentListener(manager, disposable);
          document.addDocumentListener(manager.new PriorityEventCollector(), disposable);
          int offset = text.indexOf('1');
          CommandProcessor.getInstance().runUndoTransparentAction(() -> document.replaceString(offset, offset + 1, "2"));
          assertFalse(manager.isCommitted(document));
          assertEquals(text, manager.getLastCommittedText(document).toString());
          assertEquals(1, manager.getEventsSinceCommit(document).size());
          assertEquals(new TextRange(offset, offset + 1), LiveDocumentCommitAccess.getChangedPsiRange(
              file, document, manager.getLastCommittedText(document), document.getImmutableCharSequence()));
          CommandProcessor.getInstance().runUndoTransparentAction(() -> document.replaceString(offset, offset + 1, "1"));
          assertFalse(manager.isCommitted(document));
          assertNull(LiveDocumentCommitAccess.getChangedPsiRange(
              file, document, manager.getLastCommittedText(document), document.getImmutableCharSequence()));
          ASTNode root = file.getNode();
          assertNotNull(root);
          List<BooleanRunnable> injected = LiveDocumentCommitAccess.reparseChangedInjectedFragments(
              manager, document, file, new TextRange(offset, offset + 1), new EmptyProgressIndicator(), root, root);
          assertTrue(injected.isEmpty());
          AtomicInteger callbacks = new AtomicInteger();
          manager.addRunOnCommit(document, () -> {
            assertTrue(application.isDispatchThread());
            assertTrue(manager.isCommitted(document));
            assertTrue(manager.getEventsSinceCommit(document).isEmpty());
            callbacks.incrementAndGet();
          });
          AtomicInteger finishes = new AtomicInteger();
          assertTrue(LiveDocumentCommitAccess.finishCommit(
              manager, document, Collections.singletonList(() -> {
                assertTrue(manager.isCommitInProgress());
                assertTrue(ProgressManager.getInstance().isInNonCancelableSection());
                finishes.incrementAndGet();
                return true;
              }), injected, true, "android-access-reverted"));
          assertEquals(1, finishes.get());
          assertEquals(1, callbacks.get());
          assertTrue(manager.isCommitted(document));
          assertTrue(manager.getEventsSinceCommit(document).isEmpty());
          assertEquals(text, manager.getLastCommittedText(document).toString());
          assertEquals(text, file.getText());
          assertSame(root, file.getNode());
        });
      } finally {
        Disposer.dispose(disposable);
      }
    });
  }
}