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
import com.tom.rv2ide.lsp.models.DiagnosticItem
import com.tom.rv2ide.lsp.models.DiagnosticSeverity
import com.tom.rv2ide.lsp.models.LineIndex
import com.tom.rv2ide.models.Range
import com.tom.rv2ide.progress.ICancelChecker
import java.nio.file.Files
import org.jetbrains.kotlin.com.intellij.codeInsight.ConcurrencyAnnotationsManager
import org.jetbrains.kotlin.com.intellij.codeInspection.InspectionManager
import org.jetbrains.kotlin.com.intellij.codeInspection.ProblemsHolder
import org.jetbrains.kotlin.com.intellij.codeInspection.dataFlow.Mutability
import org.jetbrains.kotlin.com.intellij.codeInspection.defUse.DefUseInspection
import org.jetbrains.kotlin.com.intellij.java.JavaBundle
import org.jetbrains.kotlin.com.intellij.openapi.application.ApplicationManager
import org.jetbrains.kotlin.com.intellij.openapi.progress.EmptyProgressIndicator
import org.jetbrains.kotlin.com.intellij.openapi.progress.ProcessCanceledException
import org.jetbrains.kotlin.com.intellij.openapi.progress.ProgressManager
import org.jetbrains.kotlin.com.intellij.openapi.roots.ProjectFileIndex
import org.jetbrains.kotlin.com.intellij.openapi.util.Computable
import org.jetbrains.kotlin.com.intellij.psi.PsiMethodCallExpression
import org.jetbrains.kotlin.com.intellij.psi.PsiNewExpression
import org.jetbrains.kotlin.com.intellij.psi.PsiReferenceExpression
import org.jetbrains.kotlin.com.intellij.psi.impl.java.stubs.index.JavaAnnotationIndex
import org.jetbrains.kotlin.com.intellij.psi.search.GlobalSearchScope
import org.jetbrains.kotlin.com.intellij.psi.util.PropertyUtil
import org.jetbrains.kotlin.com.intellij.psi.util.PsiTreeUtil
import org.junit.Assert.assertEquals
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
class JavaPsiUnusedAssignmentInspectionCapabilityTest {
  @Test
  fun publishesOfficialUnusedAssignmentsAcrossEditsAndPropagatesCancellation() {
    withWorkspace {
      val path = fixturePath(
          "app/src/main/java/com/tom/rv2ide/testing/kotlinfixture/app/JavaPsiUnusedAssignmentInspection.java",
      )
      val disk = "package com.tom.rv2ide.testing.kotlinfixture.app;\nclass JavaPsiUnusedAssignmentInspection {}"
      val previousDisk = if (Files.exists(path)) Files.readAllBytes(path) else null
      val content = """
          package com.tom.rv2ide.testing.kotlinfixture.app;

          class JavaPsiUnusedAssignmentInspection {
            private int state;
            static final Sfc sfsField = new Sfc();

            void use() {
              sfsField.toString();
            }

            @interface TypeQualifierNickname {}

            @TypeQualifierNickname
            void accessBinWithAnno(java.util.List lst) {
              java.util.Collections.sort(lst);
            }

            {
              int prepared = 33;
              prepared = 44;
              state = prepared;
            }

            int compute(int input) {
              int total = 11;
              total = 22;
              total = input;
              return total;
            }

            java.util.function.IntSupplier supplier() {
              return () -> {
                int candidate = 55;
                candidate = 56;
                return candidate;
              };
            }

            int overwriteField(int next) {
              state = 66;
              state = next;
              return state + new android.graphics.Rect().right;
            }

            void accessStatic() {
              wereCall();
            }

            static void wereCall() {}

            int getState() { return state; }

            void declarationOnly() {
              int unreferenced = 77;
            }

            @SuppressWarnings("UnusedAssignment")
            int suppressed(int replacement) {
              int local = 88;
              local = replacement;
              return local;
            }
          }

          class Sfc {}
      """.trimIndent().replace("    return total;", buildString {
        repeat(96) { i -> append("    if ((input & 1) != 0) total += ${i + 1};\n") }
        append("    return total;")
      })
      val edited = content.replace("int prepared = 33;\n    prepared = 44;", "int prepared = 44;")
          .replace("int total = 11;\n    total = 22;\n    total = input;", "int total = input;")
          .replace("int candidate = 55;\n      candidate = 56;", "int candidate = 56;")
          .replace("    state = 66;\n", "")
          .replace("int getState() { return state; }", "int getState() { return state + 1; }")
          .replace("  @TypeQualifierNickname\n", "")
          .replace("@interface TypeQualifierNickname", "@interface EditedCallMarker")
          .replace("  void accessStatic()", "  @EditedCallMarker\n  void accessStatic()")
      try {
        Files.write(path, disk.toByteArray())
        openDocument(path, content, version = 1, revision = 3201L)
        prepareAnalysisPaths()
        runAnalysis {
          val environment = LiveAnalysisEnvironment(KotlinProjectClasspathProvider(workspace), analysisApiJar())
          try {
            val started = environment.start()
            assertTrue(environment.startFailure?.stackTraceToString(), started)
            val resolver = LiveJavaDiagnosticsResolver(environment)
            fun diagnostics(version: Int, revision: Long): List<DiagnosticItem> = requireNotNull(
                resolver.diagnostics(path, ICancelChecker.NOOP, version, revision),
            ).also { items ->
              assertEquals(emptyList<DiagnosticItem>(), items.filter { it.severity == DiagnosticSeverity.ERROR })
            }
            fun assertPsiLookups(version: Int, revision: Long, expectedField: String?, expectAnnotation: Boolean) {
              AnalysisApiGuard.withAccess(ICancelChecker.NOOP) {
                ApplicationManager.getApplication().runReadAction(Computable {
                  environment.project.analysisRead {
                    val file = requireNotNull(environment.javaFiles.currentFile(path, version, revision))
                    val klass = file.classes.single { it.name == "JavaPsiUnusedAssignmentInspection" }
                    val sfc = file.classes.single { it.name == "Sfc" }
                    val field = requireNotNull(klass.findFieldByName("sfsField", false))
                    val creation = field.initializer as PsiNewExpression
                    assertSame(sfc, creation.classReference?.resolve())
                    val use = klass.findMethodsByName("use", false).single()
                    val useCall = requireNotNull(PsiTreeUtil.findChildOfType(use, PsiMethodCallExpression::class.java))
                    val receiver = useCall.methodExpression.qualifierExpression as PsiReferenceExpression
                    assertSame(field, receiver.resolve())
                    assertEquals("java.lang.Object", useCall.resolveMethod()?.containingClass?.qualifiedName)
                    assertNull(field.computeConstantValue())
                    assertTrue("net.jcip.annotations.Immutable" in ConcurrencyAnnotationsManager.getInstance(file.project).immutableAnnotations)
                    assertEquals(Mutability.UNKNOWN, Mutability.getMutability(field))
                    val caller = klass.findMethodsByName("accessStatic", false).single()
                    val call = requireNotNull(PsiTreeUtil.findChildOfType(caller, PsiMethodCallExpression::class.java))
                    val target = klass.findMethodsByName("wereCall", false).single()
                    assertNull(call.methodExpression.qualifierExpression)
                    assertSame(target, call.resolveMethod())
                    assertTrue(target.isPhysical)
                    assertNull(PropertyUtil.getFieldOfGetter(target))
                    val getter = klass.findMethodsByName("getState", false).single()
                    assertEquals(expectedField, PropertyUtil.getFieldOfGetter(getter)?.name)
                    val access = klass.findMethodsByName("accessBinWithAnno", false).single()
                    val sortCall = requireNotNull(PsiTreeUtil.findChildOfType(access, PsiMethodCallExpression::class.java))
                    val sort = requireNotNull(sortCall.resolveMethod())
                    assertEquals("java.util.Collections", sort.containingClass?.qualifiedName)
                    assertEquals("sort", sort.name)
                    assertTrue(ProjectFileIndex.getInstance(file.project).isInLibraryClasses(sort.containingFile.virtualFile))
                    val annotations = JavaAnnotationIndex.getInstance()
                    val allScope = GlobalSearchScope.allScope(file.project)
                    val fileScope = GlobalSearchScope.fileScope(file)
                    fun inFixture(name: String) = annotations.getAnnotations(name, file.project, allScope)
                        .filter { it.containingFile.name == file.name }
                    val present = if (expectAnnotation) "TypeQualifierNickname" else "EditedCallMarker"
                    val absent = if (expectAnnotation) "EditedCallMarker" else "TypeQualifierNickname"
                    val owner = if (expectAnnotation) access else caller
                    val other = if (expectAnnotation) caller else access
                    val expected = owner.modifierList.annotations.single()
                    val hit = inFixture(present).single()
                    assertSame(file, hit.containingFile)
                    assertSame(expected, hit)
                    assertSame(expected, annotations.getAnnotations(present, file.project, fileScope).single())
                    assertTrue(other.modifierList.annotations.isEmpty())
                    assertTrue(inFixture(absent).isEmpty())
                    assertTrue(annotations.getAnnotations(absent, file.project, fileScope).isEmpty())
                  }
                })
              }
            }
            val index = LineIndex.from(content)
            fun warning(start: Int, anchor: String, message: String) = DiagnosticItem(
                message = message,
                code = "UnusedAssignment",
                range = Range(index.indexToPosition(start), index.indexToPosition(start + anchor.length)),
                source = "java-inspection",
                severity = DiagnosticSeverity.WARNING,
            )
            fun initializer(name: String, value: String) = warning(
                content.indexOf("$name = $value") + name.length + 3, value,
                JavaBundle.message("inspection.unused.assignment.problem.descriptor2", name)
                    .replace("<code>$name</code>", "'$name'").replace("<code>#ref</code>", "'$value'").replace(" #loc", ""),
            )
            fun assignment(name: String, value: String) = warning(
                content.indexOf("$name = $value"), name,
                JavaBundle.message("inspection.unused.assignment.problem.descriptor3", value)
                    .replace("<code>$value</code>", "'$value'").replace("<code>#ref</code>", "'$name'").replace(" #loc", ""),
            )

            val initial = diagnostics(1, 3201L)
            val warnings = initial.filter { it.code == "UnusedAssignment" }
            assertEquals(listOf(
                initializer("prepared", "33"), initializer("total", "11"), assignment("total", "22"),
                initializer("candidate", "55"), assignment("state", "66"),
            ), warnings)
            assertTrue(warnings.all { it.extra.javaClass == Any::class.java })
            val unused = initial.single { it.code == "unused" }
            val unusedStart = content.indexOf("unreferenced")
            assertEquals(Range(index.indexToPosition(unusedStart), index.indexToPosition(unusedStart + "unreferenced".length)), unused.range)
            assertEquals(Any::class.java, unused.extra.javaClass)
            assertPsiLookups(1, 3201L, "state", expectAnnotation = true)

            changeDocument(path, content, edited, version = 2, revision = 3202L)
            environment.javaFiles.refresh(path)
            val updated = diagnostics(2, 3202L)
            assertEquals(emptyList<DiagnosticItem>(), updated.filter { it.code == "UnusedAssignment" })
            val updatedUnused = updated.single { it.code == "unused" }
            val updatedIndex = LineIndex.from(edited)
            val updatedStart = edited.indexOf("unreferenced")
            assertEquals(unused.message, updatedUnused.message)
            assertEquals(Range(updatedIndex.indexToPosition(updatedStart), updatedIndex.indexToPosition(updatedStart + "unreferenced".length)), updatedUnused.range)
            assertEquals(Any::class.java, updatedUnused.extra.javaClass)
            assertPsiLookups(2, 3202L, null, expectAnnotation = false)
            assertNull(resolver.diagnostics(path, ICancelChecker.NOOP, 1, 3201L))
            AnalysisApiGuard.withAccess(ICancelChecker.NOOP) {
              ApplicationManager.getApplication().runReadAction(Computable {
                environment.project.analysisRead {
                  val file = requireNotNull(environment.javaFiles.currentFile(path, 2, 3202L))
                  val fixtureClass = file.classes.single { it.name == "JavaPsiUnusedAssignmentInspection" }
                  val overwriteField = fixtureClass.findMethodsByName("overwriteField", false).single()
                  val constructorCall = requireNotNull(PsiTreeUtil.findChildOfType(overwriteField, PsiNewExpression::class.java))
                  val constructor = requireNotNull(constructorCall.resolveConstructor())
                  assertEquals("android.graphics.Rect", constructor.containingClass?.qualifiedName)
                  val constructorFile = requireNotNull(constructor.containingFile.virtualFile)
                  assertTrue(
                      "Library constructor expected, resolved to ${constructorFile.path}",
                      ProjectFileIndex.getInstance(file.project).isInLibrary(constructorFile),
                  )

                  val method = fixtureClass.findMethodsByName("compute", false).single()
                  val holder = ProblemsHolder(InspectionManager.getInstance(file.project), file, true)
                  val visitor = DefUseInspection().buildVisitor(holder, true)
                  val indicator = EmptyProgressIndicator()
                  assertThrows(ProcessCanceledException::class.java) {
                    ProgressManager.getInstance().runProcess(Runnable {
                      indicator.cancel()
                      method.accept(visitor)
                    }, indicator)
                  }
                }
              })
            }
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
