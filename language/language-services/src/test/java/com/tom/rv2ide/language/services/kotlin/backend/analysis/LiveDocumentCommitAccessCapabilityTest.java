package com.tom.rv2ide.language.services.kotlin.backend.analysis;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import com.tom.rv2ide.app.BaseApplication;
import com.tom.rv2ide.language.services.kotlin.backend.analysis.environment.KotlinProjectEnvironmentBootstrap;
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
import org.jetbrains.kotlin.com.intellij.openapi.progress.ProgressIndicator;
import org.jetbrains.kotlin.com.intellij.openapi.progress.ProgressManager;
import org.jetbrains.kotlin.com.intellij.openapi.project.Project;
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
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

@RunWith(RobolectricTestRunner.class)
@Config(application = BaseApplication.class)
public class LiveDocumentCommitAccessCapabilityTest {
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
  public void delegatesEventRangeAndOfficialFinishForRevertedDocument() {
    KotlinAnalysisTestSupport.INSTANCE.prepareAnalysisPaths();
    Disposable disposable = Disposer.newDisposable("document-commit-access");
    try {
      KotlinCoreProjectEnvironment environment = createEnvironment(disposable);
      Application application = environment.getEnvironment().getApplication();
      assertTrue(application.isDispatchThread());
      assertTrue(EDT.isCurrentThreadEdt());
      assertFalse(isEdtOnBackgroundThread());
      assertSame(LiveDocumentCommitAccess.class.getClassLoader(), PsiDocumentManagerBase.class.getClassLoader());
      assertSame(LiveDocumentCommitAccess.class.getClassLoader(), ChangedPsiRangeUtil.class.getClassLoader());
      CoreApplicationEnvironment.registerExtensionPoint(
          application.getExtensionArea(), DocumentWriteAccessGuard.EP_NAME, DocumentWriteAccessGuard.class);
      application.runWriteAction(() -> {
        Project project = environment.getProject();
        String text = "class CommitAccessProbe { int value = 1; }";
        PsiFile file = createFile(project, text);
        PsiDocumentManagerBase manager = (PsiDocumentManagerBase)PsiDocumentManager.getInstance(project);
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
        assertEquals(text, file.getText());
        assertEquals(new TextRange(offset, offset + 1), LiveDocumentCommitAccess.getChangedPsiRange(
            file, document, manager.getLastCommittedText(document), document.getImmutableCharSequence()));

        CommandProcessor.getInstance().runUndoTransparentAction(() -> document.replaceString(offset, offset + 1, "1"));
        assertEquals(2, manager.getEventsSinceCommit(document).size());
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
          assertEquals(text, file.getText());
          callbacks.incrementAndGet();
        });
        assertFalse(LiveDocumentCommitAccess.finishCommit(
            manager, document, Collections.singletonList(() -> false), injected, false, "access-rejected"));
        assertFalse(manager.isCommitted(document));
        assertEquals(2, manager.getEventsSinceCommit(document).size());
        assertEquals(0, callbacks.get());

        AtomicInteger finishes = new AtomicInteger();
        assertTrue(LiveDocumentCommitAccess.finishCommit(
            manager, document, Collections.singletonList(() -> {
              assertTrue(manager.isCommitInProgress());
              assertTrue(ProgressManager.getInstance().isInNonCancelableSection());
              finishes.incrementAndGet();
              return true;
            }), injected, true, "access-reverted"));
        assertEquals(1, finishes.get());
        assertEquals(1, callbacks.get());
        assertTrue(manager.isCommitted(document));
        assertTrue(manager.getEventsSinceCommit(document).isEmpty());
        assertFalse(manager.isCommitInProgress());
        assertEquals(text, manager.getLastCommittedText(document).toString());
        assertEquals(text, document.getText());
        assertSame(root, file.getNode());
      });
    } finally {
      Disposer.dispose(disposable);
    }
  }

  @Test
  public void dispatchesInjectedPreparationToManagerOverride() {
    KotlinAnalysisTestSupport.INSTANCE.prepareAnalysisPaths();
    Disposable disposable = Disposer.newDisposable("document-commit-injected-access");
    try {
      KotlinCoreProjectEnvironment environment = createEnvironment(disposable);
      environment.getEnvironment().getApplication().runWriteAction(() -> {
        Project project = environment.getProject();
        PsiFile file = createFile(project, "class CommitAccessProbe { int value = 1; }");
        Document document = FileDocumentManager.getInstance().getDocument(file.getViewProvider().getVirtualFile());
        assertNotNull(document);
        ASTNode root = file.getNode();
        assertNotNull(root);
        TextRange range = new TextRange(0, document.getTextLength());
        ProgressIndicator indicator = new EmptyProgressIndicator();
        InjectionProbe manager = new InjectionProbe(project);
        Disposer.register(disposable, manager);
        List<BooleanRunnable> result = LiveDocumentCommitAccess.reparseChangedInjectedFragments(
            manager, document, file, range, indicator, root, root);
        assertSame(manager.result, result);
        assertSame(document, manager.document);
        assertSame(file, manager.file);
        assertSame(range, manager.range);
        assertSame(indicator, manager.indicator);
        assertSame(root, manager.oldRoot);
        assertSame(root, manager.newRoot);
        assertEquals(1, manager.calls);
      });
    } finally {
      Disposer.dispose(disposable);
    }
  }

  private static KotlinCoreProjectEnvironment createEnvironment(Disposable disposable) {
    CompilerConfiguration configuration = new CompilerConfiguration();
    configuration.put(CLIConfigurationKeys.INTELLIJ_PLUGIN_ROOT, KotlinAnalysisTestSupport.INSTANCE.analysisApiJar());
    return KotlinProjectEnvironmentBootstrap.INSTANCE.createProjectEnvironment(disposable, configuration);
  }

  private static PsiFile createFile(Project project, String text) {
    PsiFile file = PsiFileFactory.getInstance(project).createFileFromText(
        "CommitAccessProbe.java", JavaLanguage.INSTANCE, text, true, false);
    FileManagerImpl files = (FileManagerImpl)((PsiManagerImpl)PsiManager.getInstance(project)).getFileManager();
    files.setViewProvider(file.getViewProvider().getVirtualFile(), file.getViewProvider());
    return file;
  }

  private static final class InjectionProbe extends PsiDocumentManagerBase {
    private final List<BooleanRunnable> result = Collections.singletonList(() -> true);
    private Document document;
    private PsiFile file;
    private TextRange range;
    private ProgressIndicator indicator;
    private ASTNode oldRoot;
    private ASTNode newRoot;
    private int calls;

    private InjectionProbe(Project project) {
      super(project);
    }

    @Override
    protected List<BooleanRunnable> reparseChangedInjectedFragments(
        Document document, PsiFile file, TextRange range, ProgressIndicator indicator, ASTNode oldRoot, ASTNode newRoot) {
      this.document = document;
      this.file = file;
      this.range = range;
      this.indicator = indicator;
      this.oldRoot = oldRoot;
      this.newRoot = newRoot;
      calls++;
      return result;
    }
  }
}