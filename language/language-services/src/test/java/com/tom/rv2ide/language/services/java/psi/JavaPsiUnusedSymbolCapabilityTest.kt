package com.tom.rv2ide.language.services.java.psi

import com.tom.rv2ide.app.BaseApplication
import com.tom.rv2ide.language.services.java.diagnostics.JavaDiagnosticsInterop
import com.tom.rv2ide.language.services.kotlin.backend.analysis.KotlinAnalysisTestSupport.fixturePath
import com.tom.rv2ide.language.services.kotlin.backend.analysis.KotlinAnalysisTestSupport.runAnalysis
import com.tom.rv2ide.language.services.kotlin.backend.analysis.KotlinAnalysisTestSupport.withRuntime
import com.tom.rv2ide.language.services.kotlin.backend.analysis.KotlinAnalysisTestSupport.withWorkspace
import com.tom.rv2ide.lsp.models.DiagnosticItem
import com.tom.rv2ide.lsp.models.DiagnosticSeverity
import com.tom.rv2ide.lsp.models.LineIndex
import com.tom.rv2ide.models.Range
import com.tom.rv2ide.progress.ICancelChecker
import com.tom.rv2ide.language.services.kotlin.backend.analysis.KotlinAnalysisTestSupport
import com.tom.rv2ide.language.services.kotlin.backend.analysis.environment.LiveAnalysisEnvironment
import com.tom.rv2ide.language.services.kotlin.backend.analysis.environment.analysisRead
import com.tom.rv2ide.language.services.kotlin.backend.analysis.scheduler.AnalysisApiGuard
import com.tom.rv2ide.language.services.kotlin.classpath.KotlinProjectClasspathProvider
import org.jetbrains.kotlin.com.intellij.codeInsight.MetaAnnotationUtil
import org.jetbrains.kotlin.com.intellij.codeInsight.daemon.JavaErrorBundle
import org.jetbrains.kotlin.com.intellij.codeInspection.deadCode.UnusedDeclarationInspectionBase
import org.jetbrains.kotlin.com.intellij.lang.java.JavaLanguage
import org.jetbrains.kotlin.com.intellij.openapi.application.ApplicationManager
import org.jetbrains.kotlin.com.intellij.openapi.util.Computable
import org.jetbrains.kotlin.com.intellij.profile.codeInspection.InspectionProjectProfileManager
import org.jetbrains.kotlin.com.intellij.psi.PsiLiteralExpression
import org.jetbrains.kotlin.com.intellij.psi.PsiModifier
import org.jetbrains.kotlin.com.intellij.psi.impl.source.resolve.reference.impl.JavaLangClassMemberReference
import org.jetbrains.kotlin.com.intellij.psi.impl.source.resolve.reference.impl.providers.JavaClassReference
import org.jetbrains.kotlin.com.intellij.psi.util.PsiTreeUtil
import org.jetbrains.kotlin.com.intellij.uast.UastModificationTracker
import org.jetbrains.uast.UastLanguagePlugin
import java.nio.file.Files
import java.util.concurrent.CancellationException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = BaseApplication::class)
class JavaPsiUnusedSymbolCapabilityTest {
  @Test
  fun officialLocalUnusedDiagnosticsPreserveSuppressionRangesAndDocumentIdentity() {
    withWorkspace {
      val path = fixturePath("app/src/main/java/com/tom/rv2ide/testing/kotlinfixture/app/JavaPsiUnusedSymbol.java")
      val disk = "package com.tom.rv2ide.testing.kotlinfixture.app; class JavaPsiUnusedSymbol {}"
      val previousDisk = if (Files.exists(path)) Files.readAllBytes(path) else null
      val content = """
          package com.tom.rv2ide.testing.kotlinfixture.app;
          class JavaPsiUnusedSymbol {
            void localUsage() {
              int deadLocal = 4;
              int writeOnlyLocal = 5;
              writeOnlyLocal = 6;
              int liveLocal = 7;
              @SuppressWarnings("unused") int suppressedLocal = 8;
              //noinspection unused
              int commentSuppressedLocal = 9;
              class LocalType {}
              class HiddenType {}
              System.out.println(liveLocal);
            }
            public static class PublicType {}
          }
      """.trimIndent()
      Files.write(path, disk.toByteArray())
      try {
        openDocument(path, content, version = 1, revision = 1301L)
        withRuntime(workspace) { runtime ->
          runAnalysis { runtime.onFileOpened(path) }
          fun diagnostics(version: Int = 1, revision: Long = 1301L) = runAnalysis {
            when (val result = JavaDiagnosticsInterop.diagnostics(path, ICancelChecker.NOOP, version, revision)) {
              is JavaDiagnosticsInterop.Result.Success -> result.diagnostics
              JavaDiagnosticsInterop.Result.Unavailable -> error("shared Java diagnostics unavailable")
              is JavaDiagnosticsInterop.Result.Failure -> throw result.error
            }
          }
          val items = diagnostics().filter { it.code == "unused" }
          assertTrue(items.isNotEmpty())
          assertTrue(items.all { it.source == "java-inspection" && it.severity == DiagnosticSeverity.WARNING })
          assertTrue(items.all { it.extra.javaClass == Any::class.java })
          val names = items.map { highlightedName(content, it) }.toSet()
          assertEquals(setOf("deadLocal", "writeOnlyLocal", "LocalType", "HiddenType"), names)
          val expectedMessages = mapOf(
              "deadLocal" to "local.variable.is.never.used",
              "writeOnlyLocal" to "local.variable.is.not.used.for.reading",
              "LocalType" to "local.class.is.not.used",
              "HiddenType" to "local.class.is.not.used",
          )
          items.forEach { item ->
            val name = highlightedName(content, item)
            assertEquals(JavaErrorBundle.message(expectedMessages.getValue(name), name), item.message)
          }

          assertEquals(JavaDiagnosticsInterop.Result.Unavailable, runAnalysis {
            JavaDiagnosticsInterop.diagnostics(path, ICancelChecker.NOOP, 0, 1301L)
          })
          assertEquals(JavaDiagnosticsInterop.Result.Unavailable, runAnalysis {
            JavaDiagnosticsInterop.diagnostics(path, ICancelChecker.NOOP, 1, 1300L)
          })
          assertThrows(CancellationException::class.java) {
            JavaDiagnosticsInterop.diagnostics(path, ICancelChecker.CANCELLED, 1, 1301L)
          }

          val updated = content.replace("System.out.println(liveLocal);", "System.out.println(liveLocal + deadLocal);")
          openDocument(path, updated, version = 2, revision = 1302L)
          runAnalysis { runtime.onFileOpened(path) }
          val refreshed = diagnostics(2, 1302L).filter { it.code == "unused" }
          assertTrue(refreshed.isNotEmpty())
          assertTrue(refreshed.none { highlightedName(updated, it) == "deadLocal" })
          assertTrue(refreshed.all { it.extra.javaClass == Any::class.java })
          assertEquals(JavaDiagnosticsInterop.Result.Unavailable, runAnalysis {
            JavaDiagnosticsInterop.diagnostics(path, ICancelChecker.NOOP, 1, 1301L)
          })
          assertEquals(disk, Files.readAllBytes(path).decodeToString())
        }
      } finally {
        closeDocument(path)
        if (previousDisk == null) Files.deleteIfExists(path) else Files.write(path, previousDisk)
      }
    }
  }

  @Test
  fun officialUnusedLocalBindingsRefreshAcrossEdits() {
    withWorkspace {
      val path = fixturePath("app/src/main/java/com/tom/rv2ide/testing/kotlinfixture/app/JavaPsiLocalUnusedBranches.java")
      val disk = "package com.tom.rv2ide.testing.kotlinfixture.app;\nclass JavaPsiLocalUnusedBranches {}"
      val previousDisk = if (Files.exists(path)) Files.readAllBytes(path) else null
      val content = """
          package com.tom.rv2ide.testing.kotlinfixture.app;

          class JavaPsiLocalUnusedBranches {
            void exercise(String[] values, Object candidate) throws java.io.IOException {
              for (String deadItem : values) {
                System.out.println(1);
              }
              for (String usedItem : values) {
                System.out.println(usedItem);
              }
              for (String ignoredItem : values) {
                System.out.println(3);
              }
              if (candidate instanceof String deadPattern) {
                System.out.println(2);
              }
              if (candidate instanceof CharSequence usedPattern) {
                System.out.println(usedPattern.length());
              }
              try (java.io.Reader deadResource = new java.io.StringReader("first");
                   java.io.Reader usedResource = new java.io.StringReader("second")) {
                System.out.println(usedResource.read());
              }
            }
          }
      """.trimIndent()
      val expected = listOf(
          "deadItem" to "parameter.is.not.used",
          "deadPattern" to "pattern.variable.is.not.used",
          "deadResource" to "local.variable.is.never.used",
      )
      try {
        Files.write(path, disk.toByteArray())
        openDocument(path, content, version = 1, revision = 3001L)
        withRuntime(workspace) { runtime ->
          fun diagnostics(version: Int, revision: Long) = runAnalysis {
            JavaDiagnosticsInterop.diagnostics(path, ICancelChecker.NOOP, version, revision)
          }
          fun warnings(version: Int, revision: Long): List<DiagnosticItem> {
            val items = when (val result = diagnostics(version, revision)) {
              is JavaDiagnosticsInterop.Result.Success -> result.diagnostics
              JavaDiagnosticsInterop.Result.Unavailable -> error("shared Java diagnostics unavailable")
              is JavaDiagnosticsInterop.Result.Failure -> throw result.error
            }
            assertEquals(emptyList<DiagnosticItem>(), items.filter { it.severity == DiagnosticSeverity.ERROR })
            return items.filter { it.code == "unused" }
          }

          runAnalysis { runtime.onFileOpened(path) }
          val initial = warnings(1, 3001L)
          assertEquals(expected.map { it.first }, initial.map { highlightedName(content, it) })
          val index = LineIndex.from(content)
          expected.forEachIndexed { i, (name, messageKey) ->
            val start = content.indexOf(name)
            val end = start + name.length
            assertEquals(JavaErrorBundle.message(messageKey, name), initial[i].message)
            assertEquals(Range(index.indexToPosition(start), index.indexToPosition(end)), initial[i].range)
            assertEquals("java-inspection", initial[i].source)
            assertEquals(DiagnosticSeverity.WARNING, initial[i].severity)
            assertEquals(Any::class.java, initial[i].extra.javaClass)
          }

          val edited = content.replace("println(1)", "println(deadItem)")
              .replace("println(2)", "println(deadPattern)")
              .replace("println(usedResource.read())", "println(usedResource.read() + deadResource.read())")
          changeDocument(path, content, edited, version = 2, revision = 3002L)
          runAnalysis { runtime.onFileContentChanged(path) }
          assertEquals(emptyList<DiagnosticItem>(), warnings(2, 3002L))
          assertEquals(JavaDiagnosticsInterop.Result.Unavailable, diagnostics(1, 3001L))
          assertEquals(disk, Files.readAllBytes(path).decodeToString())
        }
      } finally {
        closeDocument(path)
        if (previousDisk == null) Files.deleteIfExists(path) else Files.write(path, previousDisk)
      }
    }
  }

  @Test
  fun officialPrivateUnusedDiagnosticsTrackMembersParametersAndOverlayChanges() {
    withWorkspace {
      val path = fixturePath("app/src/main/java/com/tom/rv2ide/testing/kotlinfixture/app/JavaPsiPrivateUnused.java")
      val disk = "package com.tom.rv2ide.testing.kotlinfixture.app; public class JavaPsiPrivateUnused {}"
      val previousDisk = if (Files.exists(path)) Files.readAllBytes(path) else null
      val reflectiveName = "com.tom.rv2ide.testing.kotlinfixture.app.JavaPsiPrivateUnused\$ReflectiveNested"
      val reflectiveFieldName = "deadField"
      val reflectiveMethodName = "deadMethod"
      val content = """
          package com.tom.rv2ide.testing.kotlinfixture.app;
          public class JavaPsiPrivateUnused implements java.io.Serializable {
            private static final long serialVersionUID = 1L;
            private int deadField = 1;
            private int writeOnlyField;
            private int readOnlyField;
            private int liveField = 2;
            @SuppressWarnings("unused") private int suppressedField = 3;
            public int externalField;
            protected int inheritedField;
            int packageField;
            private static class DeadNested {}
            private static class LiveNested {}
            private static class ReflectiveNested {}
            @SuppressWarnings("unused") private static class SuppressedNested {}
            private static class ConstructorOwner {
              private ConstructorOwner() {}
              private ConstructorOwner(int usedCtorParameter) { System.out.println(usedCtorParameter); }
            }
            private <UnusedType> void deadMethod() {}
            private void liveMethod(int deadParameter, int liveParameter) {
              System.out.println(liveParameter + liveField + readOnlyField);
              writeOnlyField = 3;
            }
            private void recursive(int recursiveParameter, int readParameter) {
              if (readParameter > 0) recursive(recursiveParameter, readParameter - 1);
            }
            @SuppressWarnings("unused") private void suppressedMethod(int suppressedParameter) {}
            public void api(int publicParameter) {}
            protected void inherited(int protectedParameter) {}
            void packageApi(int packageParameter) {}
            public void caller() throws ClassNotFoundException {
              liveMethod(1, 2);
              recursive(1, 2);
              new LiveNested();
              new ConstructorOwner(1);
              Class.forName("$reflectiveName");
              ClassLoader.getSystemClassLoader().loadClass("$reflectiveName");
              JavaPsiPrivateUnused.class.getDeclaredField("$reflectiveFieldName");
              JavaPsiPrivateUnused.class.getDeclaredMethod("$reflectiveMethodName");
            }
            private void readObject(java.io.ObjectInputStream stream)
                throws java.io.IOException, ClassNotFoundException {
              stream.defaultReadObject();
            }
          }
      """.trimIndent()
      try {
        Files.write(path, disk.toByteArray())
        openDocument(path, content, version = 1, revision = 1601L)
        KotlinAnalysisTestSupport.prepareAnalysisPaths()
        runAnalysis {
          val environment = LiveAnalysisEnvironment(
              KotlinProjectClasspathProvider(workspace), KotlinAnalysisTestSupport.analysisApiJar(),
          )
          try {
            val started = environment.start()
            assertTrue(environment.startFailure?.stackTraceToString(), started)
            AnalysisApiGuard.withAccess(ICancelChecker.NOOP) {
              ApplicationManager.getApplication().runReadAction(Computable {
                environment.project.analysisRead {
                  val file = requireNotNull(environment.javaFiles.currentFile(path, 1, 1601L))
                  val profile = InspectionProjectProfileManager.getInstance(environment.project).currentProfile
                  val inspection = profile.getUnwrappedTool(UnusedDeclarationInspectionBase.SHORT_NAME, file)
                      as UnusedDeclarationInspectionBase
                  assertFalse(inspection.isGlobalEnabledInEditor)
                  val local = inspection.sharedLocalInspectionTool
                  assertTrue(local.LOCAL_VARIABLE && local.CLASS && local.FIELD && local.METHOD && local.PARAMETER)
                  assertEquals(PsiModifier.PRIVATE, local.parameterVisibility)
                  val nested = requireNotNull(file.classes.single().findInnerClassByName("ReflectiveNested", false))
                  val literals = PsiTreeUtil.findChildrenOfType(file, PsiLiteralExpression::class.java)
                  val classLiterals = literals.filter { it.value == reflectiveName }
                  assertEquals(2, classLiterals.size)
                  classLiterals.forEach { classLiteral ->
                    val classReference = classLiteral.references.filterIsInstance<JavaClassReference>()
                        .single { it.rangeInElement.substring(classLiteral.text) == "ReflectiveNested" }
                    assertEquals(nested, classReference.resolve())
                  }
                  val field = file.classes.single().fields.single { it.name == reflectiveFieldName }
                  val method = file.classes.single().methods.single { it.name == reflectiveMethodName }
                  val memberReferences = literals.flatMap { literal ->
                    literal.references.filterIsInstance<JavaLangClassMemberReference>()
                  }
                  assertEquals(field, memberReferences.single { it.resolve() == field }.resolve())
                  assertEquals(method, memberReferences.single { it.resolve() == method }.resolve())
                }
              })
            }
            fun diagnostics(version: Int = 1, revision: Long = 1601L) = requireNotNull(
                environment.javaDiagnosticsResolver.diagnostics(path, ICancelChecker.NOOP, version, revision),
            ).filter { it.code == "unused" }
            val items = diagnostics()
            val expected = setOf(
                "writeOnlyField", "readOnlyField", "DeadNested", "ConstructorOwner",
                "UnusedType", "deadParameter", "recursiveParameter",
            )
            assertEquals(expected, items.map { highlightedName(content, it) }.toSet())
            assertEquals(expected.size, items.size)
            assertTrue(items.all { it.source == "java-inspection" && it.severity == DiagnosticSeverity.WARNING })
            assertTrue(items.all { it.extra.javaClass == Any::class.java })
            val updated = content
                .replace("Class.forName(\"$reflectiveName\");", "System.out.println(\"$reflectiveName\");")
                .replace("ClassLoader.getSystemClassLoader().loadClass(\"$reflectiveName\");", "System.out.println(\"$reflectiveName\");")
                .replace("JavaPsiPrivateUnused.class.getDeclaredField(\"$reflectiveFieldName\");", "System.out.println(\"$reflectiveFieldName\");")
                .replace("JavaPsiPrivateUnused.class.getDeclaredMethod(\"$reflectiveMethodName\");", "System.out.println(\"$reflectiveMethodName\");")
            openDocument(path, updated, version = 2, revision = 1602L)
            environment.javaFiles.refresh(path)
            val refreshed = diagnostics(2, 1602L)
            val refreshedExpected = expected + setOf("deadField", "deadMethod", "ReflectiveNested")
            assertEquals(refreshedExpected, refreshed.map { highlightedName(updated, it) }.toSet())
            assertEquals(refreshedExpected.size, refreshed.size)
            assertTrue(refreshed.all { it.extra.javaClass == Any::class.java })
            val directReference = updated
                .replace("System.out.println(\"$reflectiveFieldName\");", "System.out.println(deadField);")
                .replace("System.out.println(\"$reflectiveMethodName\");", "deadMethod();")
            openDocument(path, directReference, version = 3, revision = 1603L)
            environment.javaFiles.refresh(path)
            val direct = diagnostics(3, 1603L)
            val directExpected = expected + "ReflectiveNested"
            assertEquals(directExpected, direct.map { highlightedName(directReference, it) }.toSet())
            assertEquals(directExpected.size, direct.size)
            assertTrue(direct.all { it.extra.javaClass == Any::class.java })
            assertEquals(null, environment.javaDiagnosticsResolver.diagnostics(path, ICancelChecker.NOOP, 1, 1601L))
            assertEquals(disk, Files.readAllBytes(path).decodeToString())
          } finally {
            environment.close()
          }
        }
      } finally {
        closeDocument(path)
        if (previousDisk == null) Files.deleteIfExists(path) else Files.write(path, previousDisk)
      }
    }
  }

  @Test
  fun officialMetaAnnotationCacheTracksJavaOverlayChanges() {
    withWorkspace {
      val prefix = "com.tom.rv2ide.testing.kotlinfixture.app"
      val annotationsPath = fixturePath("app/src/main/java/com/tom/rv2ide/testing/kotlinfixture/app/JavaPsiMetaAnnotations.java")
      val usagePath = fixturePath("app/src/main/java/com/tom/rv2ide/testing/kotlinfixture/app/JavaPsiMetaUsage.java")
      val paths = listOf(annotationsPath, usagePath)
      val previousDisk = paths.associateWith { if (Files.exists(it)) Files.readAllBytes(it) else null }
      val annotations = "package $prefix; @interface MetaRoot {} @MetaRoot @interface MetaBridge {}"
      val usage = "package $prefix; @MetaBridge @interface MetaLeaf {} class JavaPsiMetaUsage { @MetaLeaf Object value; }"
      try {
        Files.write(annotationsPath, "package $prefix; @interface MetaRoot {} @interface MetaBridge {}".toByteArray())
        Files.write(usagePath, "package $prefix; class JavaPsiMetaUsage {}".toByteArray())
        openDocument(annotationsPath, annotations, version = 1, revision = 1401L)
        openDocument(usagePath, usage, version = 1, revision = 1401L)
        KotlinAnalysisTestSupport.prepareAnalysisPaths()
        runAnalysis {
          val environment = LiveAnalysisEnvironment(
              KotlinProjectClasspathProvider(workspace), KotlinAnalysisTestSupport.analysisApiJar(),
          )
          try {
            val started = environment.start()
            assertTrue(environment.startFailure?.stackTraceToString(), started)
            fun <T> read(action: () -> T): T = AnalysisApiGuard.withAccess(ICancelChecker.NOOP) {
              ApplicationManager.getApplication().runReadAction(Computable {
                environment.project.analysisRead(action)
              })
            }
            val tracker = read { UastModificationTracker.getInstance(environment.project) }
            read {
              assertTrue(UastLanguagePlugin.EP.extensionList.any { it.language === JavaLanguage.INSTANCE })
            }
            val originalUsage = read { requireNotNull(environment.javaFiles.currentFile(usagePath, 1, 1401L)) }
            fun verify(expected: Boolean) = read {
              val file = requireNotNull(environment.javaFiles.currentFile(usagePath, 1, 1401L))
              assertTrue(originalUsage === file)
              val field = file.classes.single { it.name == "JavaPsiMetaUsage" }.fields.single()
              assertEquals(expected, MetaAnnotationUtil.isMetaAnnotated(field, listOf("$prefix.MetaRoot")))
            }
            verify(true)
            val before = read { tracker.modificationCount }
            environment.javaFiles.refresh(annotationsPath)
            assertEquals(before, read { tracker.modificationCount })
            openDocument(annotationsPath, annotations.replace("@MetaRoot @interface", "@interface"), version = 2, revision = 1402L)
            environment.javaFiles.refresh(annotationsPath)
            val changed = read { tracker.modificationCount }
            assertTrue(changed > before)
            verify(false)
            openDocument(annotationsPath, annotations, version = 3, revision = 1403L)
            environment.javaFiles.refresh(annotationsPath)
            val restored = read { tracker.modificationCount }
            assertTrue(restored > changed)
            verify(true)
            environment.invalidateProjectFiles(annotationsPath)
            val invalidated = read { tracker.modificationCount }
            assertTrue(invalidated > restored)
            verify(true)
            closeDocument(annotationsPath)
            environment.javaFiles.refresh(annotationsPath)
            assertTrue(read { tracker.modificationCount } > invalidated)
            verify(false)
            assertEquals(usage, read { originalUsage.text })
          } finally {
            environment.close()
          }
        }
      } finally {
        paths.forEach { path ->
          closeDocument(path)
          val previous = previousDisk[path]
          if (previous == null) Files.deleteIfExists(path) else Files.write(path, previous)
        }
      }
    }
  }

  private fun highlightedName(content: String, item: DiagnosticItem): String {
    val index = LineIndex.from(content)
    val start = index.lineColumnToIndex(item.range.start.line, item.range.start.column)
    val end = index.lineColumnToIndex(item.range.end.line, item.range.end.column)
    return content.substring(start, end)
  }
}
