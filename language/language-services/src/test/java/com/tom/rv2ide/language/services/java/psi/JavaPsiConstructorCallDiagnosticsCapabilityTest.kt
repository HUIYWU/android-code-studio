package com.tom.rv2ide.language.services.java.psi

import com.tom.rv2ide.app.BaseApplication
import com.tom.rv2ide.language.services.kotlin.backend.analysis.KotlinAnalysisTestSupport.analysisApiJar
import com.tom.rv2ide.language.services.kotlin.backend.analysis.KotlinAnalysisTestSupport.fixturePath
import com.tom.rv2ide.language.services.kotlin.backend.analysis.KotlinAnalysisTestSupport.prepareAnalysisPaths
import com.tom.rv2ide.language.services.kotlin.backend.analysis.KotlinAnalysisTestSupport.runAnalysis
import com.tom.rv2ide.language.services.kotlin.backend.analysis.KotlinAnalysisTestSupport.withWorkspace
import com.tom.rv2ide.language.services.kotlin.backend.analysis.environment.LiveAnalysisEnvironment
import com.tom.rv2ide.language.services.kotlin.backend.analysis.environment.analysisRead
import com.tom.rv2ide.language.services.kotlin.backend.analysis.scheduler.AnalysisApiGuard
import com.tom.rv2ide.language.services.kotlin.backend.analysis.source.LiveJavaDiagnosticsResolver
import com.tom.rv2ide.language.services.kotlin.classpath.KotlinProjectClasspathProvider
import com.tom.rv2ide.lsp.models.DiagnosticSeverity
import com.tom.rv2ide.lsp.models.LineIndex
import com.tom.rv2ide.progress.ICancelChecker
import java.nio.file.Files
import org.jetbrains.kotlin.com.intellij.ide.highlighter.JavaFileType
import org.jetbrains.kotlin.com.intellij.openapi.application.ApplicationManager
import org.jetbrains.kotlin.com.intellij.openapi.util.Computable
import org.jetbrains.kotlin.com.intellij.psi.PsiFileFactory
import org.jetbrains.kotlin.com.intellij.psi.PsiJavaFile
import org.jetbrains.kotlin.com.intellij.psi.PsiMethod
import org.jetbrains.kotlin.com.intellij.psi.PsiMethodCallExpression
import org.jetbrains.kotlin.com.intellij.psi.PsiResolveHelper
import org.jetbrains.kotlin.com.intellij.psi.codeStyle.CodeStyleManager
import org.jetbrains.kotlin.com.intellij.psi.util.PsiTreeUtil
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = BaseApplication::class)
class JavaPsiConstructorCallDiagnosticsCapabilityTest {
  @Test
  fun diagnosesSuperCallsWithImplicitAndDeclaredParentConstructors() {
    withWorkspace {
      val path = fixturePath("app/src/main/java/com/tom/rv2ide/testing/kotlinfixture/app/JavaPsiConstructorCalls.java")
      val previousDisk = if (Files.exists(path)) Files.readAllBytes(path) else null
      val disk = "package com.tom.rv2ide.testing.kotlinfixture.app; class JavaPsiConstructorCalls {}"
      val content = """
          package com.tom.rv2ide.testing.kotlinfixture.app;
          class Clz {}
          class Clz1 extends Clz {
            public Clz1() { super(); }
          }
      """.trimIndent()
      val edited = content.replace("class Clz {}", "class Clz { Clz() {} }")
          .replace("public Clz1() { super(); }", "public Clz1() { super(); }\n  void bad() { super(); }\n  void call() { missing(); }")
      try {
        Files.write(path, disk.toByteArray())
        openDocument(path, content, version = 1, revision = 3301L)
        prepareAnalysisPaths()
        runAnalysis {
          val environment = LiveAnalysisEnvironment(KotlinProjectClasspathProvider(workspace), analysisApiJar())
          try {
            val started = environment.start()
            assertTrue(environment.startFailure?.stackTraceToString(), started)
            val resolver = LiveJavaDiagnosticsResolver(environment)
            fun diagnostics(version: Int, revision: Long) = requireNotNull(
                resolver.diagnostics(path, ICancelChecker.NOOP, version, revision),
            )
            fun assertCandidate(version: Int, revision: Long, text: String, implicit: Boolean) {
              AnalysisApiGuard.withAccess(ICancelChecker.NOOP) {
                ApplicationManager.getApplication().runReadAction(Computable {
                  environment.project.analysisRead {
                    val file = requireNotNull(environment.javaFiles.currentFile(path, version, revision))
                    val parent = file.classes.single { it.name == "Clz" }
                    val child = file.classes.single { it.name == "Clz1" }
                    val constructor = child.constructors.single()
                    val call = requireNotNull(PsiTreeUtil.findChildOfType(constructor, PsiMethodCallExpression::class.java))
                    val candidates = PsiResolveHelper.getInstance(file.project).getReferencedMethodCandidates(call, true)
                    val candidate = candidates.single().element as PsiMethod
                    assertTrue(candidate.isConstructor)
                    assertEquals("Clz", candidate.name)
                    assertEquals(0, candidate.parameterList.parametersCount)
                    if (implicit) {
                      assertTrue(parent.constructors.isEmpty())
                      assertFalse(candidate.isPhysical)
                      val style = CodeStyleManager.getInstance(file.project)
                      assertSame(candidate, style.reformat(candidate, true))
                      assertThrows(UnsupportedOperationException::class.java) { style.reformat(constructor) }
                      val unmarked = PsiFileFactory.getInstance(file.project).createFileFromText(
                          "Scratch.java", JavaFileType.INSTANCE, "class Scratch {}", 0L, false, false,
                      ) as PsiJavaFile
                      assertThrows(UnsupportedOperationException::class.java) { style.reformat(unmarked.classes.single()) }
                    } else {
                      assertSame(parent.constructors.single(), candidate)
                      assertSame(candidate, call.resolveMethod())
                    }
                    assertEquals(text, file.text)
                  }
                })
              }
            }
            val initial = diagnostics(1, 3301L)
            assertTrue(initial.toString(), initial.none { it.severity == DiagnosticSeverity.ERROR })
            assertCandidate(1, 3301L, content, implicit = true)

            changeDocument(path, content, edited, version = 2, revision = 3302L)
            environment.javaFiles.refresh(path)
            val updated = diagnostics(2, 3302L)
            val invalid = updated.single { it.code == "call.constructor.only.allowed.in.constructor" }
            assertEquals("java-codeserver", invalid.source)
            assertEquals(DiagnosticSeverity.ERROR, invalid.severity)
            assertEquals(LineIndex.from(edited).indexToPosition(edited.lastIndexOf("super();")).line, invalid.range.start.line)
            val unresolved = updated.single { it.code == "call.unresolved.name" }
            val missingStart = edited.indexOf("missing();")
            val index = LineIndex.from(edited)
            assertEquals("java-codeserver", unresolved.source)
            assertEquals(DiagnosticSeverity.ERROR, unresolved.severity)
            assertEquals(index.indexToPosition(missingStart), unresolved.range.start)
            assertEquals(index.indexToPosition(missingStart + "missing".length), unresolved.range.end)
            assertEquals(Any::class.java, unresolved.extra.javaClass)
            assertCandidate(2, 3302L, edited, implicit = false)
            assertNull(resolver.diagnostics(path, ICancelChecker.NOOP, 1, 3301L))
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
}
