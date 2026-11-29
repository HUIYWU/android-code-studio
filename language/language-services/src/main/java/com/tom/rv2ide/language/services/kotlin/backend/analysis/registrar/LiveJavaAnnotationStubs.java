package com.tom.rv2ide.language.services.kotlin.backend.analysis.registrar;

import java.io.IOException;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;
import org.jetbrains.kotlin.com.intellij.openapi.progress.ProgressManager;
import org.jetbrains.kotlin.com.intellij.openapi.vfs.VirtualFile;
import org.jetbrains.kotlin.com.intellij.psi.PsiAnnotation;
import org.jetbrains.kotlin.com.intellij.psi.PsiElement;
import org.jetbrains.kotlin.com.intellij.psi.impl.compiled.ClsFileImpl;
import org.jetbrains.kotlin.com.intellij.psi.impl.java.stubs.JavaStubElementTypes;
import org.jetbrains.kotlin.com.intellij.psi.impl.java.stubs.PsiAnnotationStub;
import org.jetbrains.kotlin.com.intellij.psi.impl.java.stubs.PsiJavaFileStub;
import org.jetbrains.kotlin.com.intellij.psi.impl.java.stubs.index.JavaStubIndexKeys;
import org.jetbrains.kotlin.com.intellij.psi.impl.source.PsiJavaFileBaseImpl;
import org.jetbrains.kotlin.com.intellij.psi.stubs.IndexSink;
import org.jetbrains.kotlin.com.intellij.psi.stubs.StubElement;
import org.jetbrains.kotlin.com.intellij.psi.stubs.StubIndexKey;
import org.jetbrains.kotlin.com.intellij.psi.stubs.StubTree;
import org.jetbrains.kotlin.com.intellij.util.Processor;
import org.jetbrains.kotlin.com.intellij.util.cls.ClsFormatException;
import org.jetbrains.org.objectweb.asm.ClassReader;

final class LiveJavaAnnotationStubs {
  private static final class NameSink implements IndexSink {
    String name;

    @Override
    public <P extends PsiElement, K> void occurrence(StubIndexKey<K, P> index, K value) {
      if (JavaStubIndexKeys.ANNOTATIONS.equals(index)) name = (String) value;
    }

    String read(PsiAnnotationStub stub) {
      name = null;
      JavaStubElementTypes.ANNOTATION.indexStub(stub, this);
      return name;
    }
  }

  static Set<String> sourceNames(PsiJavaFileBaseImpl file) {
    PsiJavaFileStub stub = (PsiJavaFileStub) JavaStubElementTypes.JAVA_FILE.getBuilder().buildStubTree(file);
    return names(new StubTree(stub, false));
  }

  static Set<String> binaryNames(VirtualFile file) throws IOException, ClsFormatException {
    byte[] bytes = file.contentsToByteArray(false);
    if (!mayHaveAnnotationStubs(new ClassReader(bytes))) return Collections.emptySet();
    PsiJavaFileStub stub = ClsFileImpl.buildFileStub(file, bytes);
    return stub == null ? Collections.emptySet() : names(new StubTree(stub, false));
  }

  private static boolean mayHaveAnnotationStubs(ClassReader reader) {
    for (int i = 1, count = reader.getItemCount(); i < count; i++) {
      int entry = reader.getItem(i);
      if (entry == 0 || reader.readByte(entry - 1) != 1) continue;
      int length = reader.readUnsignedShort(entry);
      int start = entry + 2;
      if ((length >= "Runtime".length() && startsWith(reader, start, "Runtime")) ||
          (length == "InnerClasses".length() && startsWith(reader, start, "InnerClasses"))) return true;
    }
    return false;
  }

  private static boolean startsWith(ClassReader reader, int start, String prefix) {
    for (int i = 0; i < prefix.length(); i++) {
      if (reader.readByte(start + i) != prefix.charAt(i)) return false;
    }
    return true;
  }

  private static Set<String> names(StubTree tree) {
    Set<String> names = new HashSet<>();
    NameSink sink = new NameSink();
    for (StubElement<?> stub : tree.getPlainList()) {
      ProgressManager.checkCanceled();
      if (stub instanceof PsiAnnotationStub) {
        String name = sink.read((PsiAnnotationStub) stub);
        if (name != null) names.add(name);
      }
    }
    return names;
  }

  static boolean process(StubTree tree, String name, Processor<? super PsiAnnotation> processor) {
    NameSink sink = new NameSink();
    for (StubElement<?> stub : tree.getPlainList()) {
      ProgressManager.checkCanceled();
      if (stub instanceof PsiAnnotationStub) {
        PsiAnnotationStub annotation = (PsiAnnotationStub) stub;
        if (name.equals(sink.read(annotation)) && !processor.process(annotation.getPsi())) return false;
      }
    }
    return true;
  }

  private LiveJavaAnnotationStubs() {}
}