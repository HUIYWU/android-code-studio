package com.tom.rv2ide.language.services.java.psi

import com.tom.rv2ide.app.BaseApplication
import com.tom.rv2ide.language.services.kotlin.backend.analysis.KotlinAnalysisTestSupport.analysisApiJar
import com.tom.rv2ide.language.services.kotlin.backend.analysis.KotlinAnalysisTestSupport.fixturePath
import com.tom.rv2ide.language.services.kotlin.backend.analysis.KotlinAnalysisTestSupport.prepareAnalysisPaths
import com.tom.rv2ide.language.services.kotlin.backend.analysis.KotlinAnalysisTestSupport.runAnalysis
import com.tom.rv2ide.language.services.kotlin.backend.analysis.KotlinAnalysisTestSupport.withWorkspace
import com.tom.rv2ide.language.services.kotlin.backend.analysis.environment.LiveAnalysisEnvironment
import com.tom.rv2ide.language.services.kotlin.backend.analysis.environment.analysisRead
import com.tom.rv2ide.language.services.kotlin.backend.analysis.registrar.LiveFileBasedIndex
import com.tom.rv2ide.language.services.kotlin.backend.analysis.scheduler.AnalysisApiGuard
import com.tom.rv2ide.language.services.kotlin.backend.analysis.source.withJavaDiagnosticProgress
import com.tom.rv2ide.language.services.kotlin.classpath.KotlinProjectClasspathProvider
import com.tom.rv2ide.progress.ICancelChecker
import java.nio.file.Files
import java.nio.file.Path
import org.jetbrains.kotlin.com.intellij.ide.scratch.RootType
import org.jetbrains.kotlin.com.intellij.ide.scratch.ScratchUtil
import org.jetbrains.kotlin.com.intellij.openapi.application.ApplicationManager
import org.jetbrains.kotlin.com.intellij.openapi.application.PathManager
import org.jetbrains.kotlin.com.intellij.openapi.util.Computable
import org.jetbrains.kotlin.com.intellij.openapi.util.Disposer
import org.jetbrains.kotlin.com.intellij.openapi.vfs.VirtualFile
import org.jetbrains.kotlin.com.intellij.openapi.vfs.VirtualFileManager
import org.jetbrains.kotlin.com.intellij.psi.PsiJavaFile
import org.jetbrains.kotlin.com.intellij.psi.PsiManager
import org.jetbrains.kotlin.com.intellij.psi.impl.search.JavaNullMethodArgumentIndex
import org.jetbrains.kotlin.com.intellij.psi.impl.search.JavaNullMethodArgumentIndex.MethodCallData
import org.jetbrains.kotlin.com.intellij.psi.impl.search.JavaNullMethodArgumentUtil
import org.jetbrains.kotlin.com.intellij.psi.search.GlobalSearchScope
import org.jetbrains.kotlin.com.intellij.util.Processor
import org.jetbrains.kotlin.com.intellij.util.indexing.FileBasedIndex
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = BaseApplication::class)
class JavaPsiNullMethodArgumentIndexCapabilityTest {
  @Test
  fun searchesRealNullArgumentsAcrossFilesOverloadsAndUnsavedEdits() {
    withWorkspace {
      val pkg = "package com.tom.rv2ide.testing.kotlinfixture.app;"
      val dir = "app/src/main/java/com/tom/rv2ide/testing/kotlinfixture/app"
      val target = fixturePath("$dir/NullIndexTarget.java")
      val caller = fixturePath("$dir/NullIndexCaller.java")
      val other = fixturePath("$dir/NullIndexOther.java")
      val outside = fixturePath("app/NullIndexOutside.java")
      val paths = listOf(target, caller, other, outside)
      val previous = paths.associateWith { if (Files.exists(it)) Files.readAllBytes(it) else null }
      val name = "acsNullIndexProbe"
      val disk = """
          $pkg
          class NullIndexCaller {
            String text = "$name(null, 1)";
            void call() { NullIndexTarget.$name(null, 1); }
          }
      """.trimIndent()
      val withoutNull = disk.replace("NullIndexTarget.$name(null, 1)", "NullIndexTarget.$name(new Object(), 1)")
      val switched = disk.replace("NullIndexTarget.$name(null, 1)", "NullIndexTarget.$name(null, \"editor\")")
      try {
        Files.write(target, "$pkg public class NullIndexTarget { public static void $name(Object v, int n) {} public static void $name(Object v, String s) {} }".toByteArray())
        Files.write(caller, disk.toByteArray())
        Files.write(other, "$pkg class NullIndexOther { void call() { NullIndexTarget.$name(null, \"other\"); NullIndexTarget.$name(this, null); } }".toByteArray())
        Files.write(outside, "$pkg class NullIndexOutside { void call() { NullIndexTarget.$name(null, 1); } }".toByteArray())
        prepareAnalysisPaths()
        runAnalysis {
          val env = LiveAnalysisEnvironment(KotlinProjectClasspathProvider(workspace), analysisApiJar())
          try {
            val started = env.start()
            assertTrue(env.startFailure?.stackTraceToString(), started)
            val project = env.project
            val index = FileBasedIndex.getInstance() as LiveFileBasedIndex
            val first = MethodCallData(name, 0)
            val second = MethodCallData(name, 1)
            fun diskFile(path: Path) = requireNotNull(VirtualFileManager.getInstance().findFileByNioPath(path))
            fun <T> read(action: () -> T): T = AnalysisApiGuard.withAccess(ICancelChecker.NOOP) {
              ApplicationManager.getApplication().runReadAction(Computable {
                project.analysisRead { withJavaDiagnosticProgress(ICancelChecker.NOOP) { index.withIdQueryCache(action) } }
              })
            }
            fun verify(version: Int?, callerHit: Boolean, intHit: Boolean, otherPresent: Boolean) = read {
              val all = GlobalSearchScope.allScope(project)
              val current = if (version == null) diskFile(caller) else {
                requireNotNull(env.javaFiles.currentFile(caller, version, 3800L + version)).viewProvider.virtualFile
              }
              val otherFiles = if (otherPresent) setOf(diskFile(other)) else emptySet()
              fun hits(keys: Set<MethodCallData>, scope: GlobalSearchScope = all): Set<VirtualFile> {
                val result = LinkedHashSet<VirtualFile>()
                assertTrue(index.getFilesWithKey(JavaNullMethodArgumentIndex.INDEX_ID, keys, Processor {
                  assertTrue(result.add(it))
                  true
                }, scope))
                return result
              }
              val callerFiles = if (callerHit) setOf(current) else emptySet()
              assertEquals(callerFiles + otherFiles, hits(setOf(first)))
              assertEquals(otherFiles, hits(setOf(first, second)))
              assertEquals(callerFiles, hits(setOf(first), GlobalSearchScope.fileScope(project, current)))
              var visits = 0
              assertFalse(index.getFilesWithKey(JavaNullMethodArgumentIndex.INDEX_ID, setOf(first), Processor {
                visits++
                false
              }, all))
              assertEquals(1, visits)
              val file = PsiManager.getInstance(project).findFile(diskFile(target)) as PsiJavaFile
              val methods = file.classes.single().findMethodsByName(name, false)
              val intMethod = methods.single { it.parameterList.parameters[1].type.canonicalText == "int" }
              val stringMethod = methods.single { it.parameterList.parameters[1].type.canonicalText == "java.lang.String" }
              assertEquals(intHit, JavaNullMethodArgumentUtil.hasNullArgument(intMethod, 0))
              assertEquals(otherPresent || (callerHit && !intHit), JavaNullMethodArgumentUtil.hasNullArgument(stringMethod, 0))
              assertEquals(otherPresent, JavaNullMethodArgumentUtil.hasNullArgument(stringMethod, 1))
            }

            verify(null, callerHit = true, intHit = true, otherPresent = true)
            openDocument(caller, withoutNull, version = 1, revision = 3801L)
            env.javaFiles.refresh(caller)
            verify(1, callerHit = false, intHit = false, otherPresent = true)
            changeDocument(caller, withoutNull, switched, version = 2, revision = 3802L)
            env.javaFiles.refresh(caller)
            verify(2, callerHit = true, intHit = false, otherPresent = true)
            Files.delete(other)
            env.invalidateProjectFiles(other)
            verify(2, callerHit = true, intHit = false, otherPresent = false)
            assertEquals(disk, Files.readAllBytes(caller).decodeToString())
            closeDocument(caller)
            env.javaFiles.refresh(caller)
            verify(null, callerHit = true, intHit = true, otherPresent = false)

            val root = object : RootType("acs-null-argument-test", "ACS test scratch") {}
            val pathKey = "${PathManager.PROPERTY_SCRATCH_PATH}/${root.id}"
            val registration = Disposer.newDisposable()
            val oldPath = System.setProperty(pathKey, caller.parent.parent.toString())
            try {
              ApplicationManager.getApplication().extensionArea.getExtensionPoint(RootType.ROOT_EP)
                  .registerExtension(root, registration)
              read {
                val file = diskFile(caller)
                assertEquals(root, RootType.forFile(file))
                assertTrue(ScratchUtil.isScratch(file))
                assertFalse(ScratchUtil.isScratch(diskFile(outside)))
              }
            } finally {
              Disposer.dispose(registration)
              if (oldPath == null) System.clearProperty(pathKey) else System.setProperty(pathKey, oldPath)
            }
            read { assertFalse(ScratchUtil.isScratch(diskFile(caller))) }
          } finally {
            env.close()
          }
        }
      } finally {
        closeDocument(caller)
        for ((path, bytes) in previous) {
          if (bytes == null) Files.deleteIfExists(path) else Files.write(path, bytes)
        }
      }
    }
  }
}