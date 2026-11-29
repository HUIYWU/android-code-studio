package org.jetbrains.kotlin.com.intellij.codeInspection.bytecodeAnalysis

import com.tom.rv2ide.app.BaseApplication
import com.tom.rv2ide.language.services.kotlin.backend.analysis.KotlinAnalysisTestSupport.analysisApiJar
import com.tom.rv2ide.language.services.kotlin.backend.analysis.KotlinAnalysisTestSupport.prepareAnalysisPaths
import com.tom.rv2ide.language.services.kotlin.backend.analysis.KotlinAnalysisTestSupport.runAnalysis
import com.tom.rv2ide.language.services.kotlin.backend.analysis.KotlinAnalysisTestSupport.withWorkspace
import com.tom.rv2ide.language.services.kotlin.backend.analysis.environment.LiveAnalysisEnvironment
import com.tom.rv2ide.language.services.kotlin.backend.analysis.environment.analysisRead
import com.tom.rv2ide.language.services.kotlin.backend.analysis.registrar.LiveLibraryBytecodeRoots
import com.tom.rv2ide.language.services.kotlin.backend.analysis.scheduler.AnalysisApiGuard
import com.tom.rv2ide.language.services.kotlin.classpath.KotlinProjectClasspathProvider
import com.tom.rv2ide.progress.ICancelChecker
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream
import org.jetbrains.kotlin.com.intellij.openapi.application.ApplicationManager
import org.jetbrains.kotlin.com.intellij.openapi.progress.EmptyProgressIndicator
import org.jetbrains.kotlin.com.intellij.openapi.progress.ProcessCanceledException
import org.jetbrains.kotlin.com.intellij.openapi.progress.ProgressManager
import org.jetbrains.kotlin.com.intellij.openapi.roots.ProjectFileIndex
import org.jetbrains.kotlin.com.intellij.openapi.util.Computable
import org.jetbrains.kotlin.com.intellij.openapi.vfs.StandardFileSystems
import org.jetbrains.kotlin.com.intellij.openapi.vfs.VirtualFile
import org.jetbrains.kotlin.com.intellij.codeInsight.NullableNotNullManager
import org.jetbrains.kotlin.com.intellij.java.library.JavaLibraryModificationTracker
import org.jetbrains.kotlin.com.intellij.openapi.util.registry.Registry
import org.jetbrains.kotlin.com.intellij.psi.JavaPsiFacade
import org.jetbrains.kotlin.com.intellij.psi.PsiMethod
import org.jetbrains.kotlin.com.intellij.psi.impl.java.stubs.index.JavaAnnotationIndex
import org.jetbrains.kotlin.com.intellij.psi.search.GlobalSearchScope
import org.jetbrains.kotlin.com.intellij.psi.search.ProjectScope
import org.jetbrains.kotlin.com.intellij.util.indexing.FileBasedIndex
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Opcodes
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = BaseApplication::class)
class JavaBytecodeEquationCapabilityTest {
  @Test
  fun queriesOfficialMemberKeysAndEquationsInExplicitFilesAndProjectLibraries() {
    withWorkspace {
      prepareAnalysisPaths()
      runAnalysis {
        val environment = LiveAnalysisEnvironment(KotlinProjectClasspathProvider(workspace), analysisApiJar())
        try {
          val started = environment.start()
          assertTrue(environment.startFailure?.stackTraceToString(), started)
          AnalysisApiGuard.withAccess(ICancelChecker.NOOP) {
            ApplicationManager.getApplication().runReadAction(Computable {
              val project = environment.project
              project.analysisRead {
                val app = requireNotNull(environment.projectContext.module(":app"))
                val stdlib = app.binaryRoots.single { it.fileName.toString() == "kotlin-stdlib-2.3.21.jar" }
                val android = app.bootClasspaths.single { it.fileName.toString() == "android.jar" }
                fun binary(jar: Path, owner: String): VirtualFile {
                  val file = requireNotNull(StandardFileSystems.jar().findFileByPath("$jar!/$owner.class"))
                  assertTrue(file.path, ProjectFileIndex.getInstance(project).isInLibraryClasses(file))
                  return file
                }
                val pair = binary(stdlib, "kotlin/Pair")
                val rect = binary(android, "android/graphics/Rect")
                val pairScope = GlobalSearchScope.fileScope(project, pair)
                val rectScope = GlobalSearchScope.fileScope(project, rect)
                val getter = Member("kotlin/Pair", "getFirst", "()Ljava/lang/Object;").hashed()
                val wrongDescriptor = Member("kotlin/Pair", "getFirst", "()I").hashed()
                val constructor = Member("android/graphics/Rect", "<init>", "()V").hashed()
                val index = FileBasedIndex.getInstance()
                val id = BytecodeAnalysisIndex().name
                assertEquals(setOf(pair), index.getContainingFiles(id, getter, pairScope).toSet())
                assertTrue(index.getContainingFiles(id, wrongDescriptor, pairScope).isEmpty())
                assertTrue(index.getContainingFiles(id, getter, rectScope).isEmpty())
                repeat(2) { assertEquals("first", getterField(pairScope, getter)) }
                assertEquals(setOf(rect), index.getContainingFiles(id, constructor, rectScope).toSet())
                assertTrue(ClassDataIndexer.getEquations(rectScope, constructor).isEmpty())
                val libraries = ProjectScope.getLibrariesScope(project)
                assertTrue(libraries.contains(pair))
                val candidates = project.getService(LiveLibraryBytecodeRoots::class.java).candidates(getter.myClass)
                val privatePair = candidates.single { it.path == pair.path }
                assertNotSame(pair.fileSystem, privatePair.fileSystem)
                assertTrue(privatePair.path, ProjectFileIndex.getInstance(project).isInLibraryClasses(privatePair))
                assertTrue("Project libraries scope rejected ${privatePair.url}", libraries.contains(privatePair))
                assertEquals(pair.path, index.getContainingFiles(id, getter, libraries).single().path)
                assertTrue(index.getContainingFiles(id, wrongDescriptor, libraries).isEmpty())
                assertEquals("first", getterField(libraries, getter))
                assertEquals(setOf(rect.path), index.getContainingFiles(id, constructor, libraries).map { it.path }.toSet())
                assertTrue(ClassDataIndexer.getEquations(libraries, constructor).isEmpty())
                assertTrue("Registry nullable inference", !Registry.`is`("java.annotations.inference.nullable.method"))
                assertTrue(Registry.`is`("java.annotations.inference.nullable.method.transitivity"))
                assertTrue("org.jetbrains.annotations.Nullable" in NullableNotNullManager.getInstance(project).nullables)
                val indicator = EmptyProgressIndicator()
                assertThrows(ProcessCanceledException::class.java) {
                  ProgressManager.getInstance().runProcess(Runnable {
                    indicator.cancel()
                    ClassDataIndexer.getEquations(pairScope, getter)
                  }, indicator)
                }
              }
            })
          }
        } finally {
          environment.close()
        }
      }
    }
  }

  private fun getterField(scope: GlobalSearchScope, key: HMember): String {
    val result = ClassDataIndexer.getEquations(scope, key).single().find(Direction.Out).orElseThrow()
    return (result as FieldAccess).name()
  }

  @Test
  fun replacesTheProjectLibraryGenerationWithoutReusingMemberOrEquationCaches() {
    withWorkspace {
      val module = workspace.androidProjects().single { it.path == ":app" }
      val stdlib = module.getCompileClasspaths().single { it.name == "kotlin-stdlib-2.3.21.jar" }.canonicalFile
      val library = module.libraryMap.values.single { it.artifact?.canonicalFile == stdlib }
      val original = library.artifact
      val archive = Files.createTempFile("acs-bytecode-generation-", ".jar").toRealPath()
      try {
        writeArchive(archive, "before")
        library.artifact = archive.toFile()
        prepareAnalysisPaths()
        runAnalysis {
          val environment = LiveAnalysisEnvironment(KotlinProjectClasspathProvider(workspace), analysisApiJar())
          try {
            val started = environment.start()
            assertTrue(environment.startFailure?.stackTraceToString(), started)
            assertTrue(archive in requireNotNull(environment.projectContext.module(":app")).binaryRoots)
            AnalysisApiGuard.withAccess(ICancelChecker.NOOP) {
              val project = environment.project
              fun <T> read(action: () -> T): T = ApplicationManager.getApplication().runReadAction(Computable {
                project.analysisRead(action)
              })
              val scope = read { ProjectScope.getLibrariesScope(project) }
              val service = read { ProjectBytecodeAnalysis.getInstance(project) }
              val tracker = JavaLibraryModificationTracker.getInstance(project)
              val id = BytecodeAnalysisIndex().name
              fun files(owner: String, method: String = "getValue") = FileBasedIndex.getInstance().getContainingFiles(
                  id, Member(owner, method, "()I").hashed(), scope,
              )
              fun verify(field: String, absent: String): VirtualFile = read {
                val file = files("fixture/Accessor").single()
                assertEquals("$archive!/fixture/Accessor.class", file.path)
                assertTrue(ProjectFileIndex.getInstance(project).isInLibraryClasses(file))
                assertEquals(file, files("fixture/Accessor", "read$field").single())
                assertTrue(files("fixture/Accessor", "read$absent").isEmpty())
                val owner = requireNotNull(JavaPsiFacade.getInstance(project).findClass("fixture.Accessor", scope))
                val method = owner.findMethodsByName("getValue", false).single()
                assertEquals(field, service.findFieldForAccessor(method)?.name)
                val annotations = JavaAnnotationIndex.getInstance()
                val hit = annotations.getAnnotations("${field}Marker", project, scope).single()
                val annotatedMethod = hit.context?.context as PsiMethod
                assertEquals("fixture.Accessor", annotatedMethod.containingClass?.qualifiedName)
                assertEquals("getValue", annotatedMethod.name)
                assertEquals(file.path, hit.containingFile.virtualFile.path)
                val nested = annotations.getAnnotations("${field}Nested", project, scope).single()
                val nestedMethod = nested.context?.context as PsiMethod
                assertEquals("fixture.Envelope.Member", nestedMethod.containingClass?.qualifiedName)
                assertEquals("getValue", nestedMethod.name)
                assertEquals("$archive!/fixture/Envelope.class", nested.containingFile.virtualFile.path)
                val accessorOnly = GlobalSearchScope.fileScope(project, file)
                assertSame(hit, annotations.getAnnotations("${field}Marker", project, accessorOnly).single())
                assertTrue(annotations.getAnnotations("${field}Nested", project, accessorOnly).isEmpty())
                assertTrue(annotations.getAnnotations("${absent}Marker", project, scope).isEmpty())
                assertTrue(annotations.getAnnotations("${absent}Nested", project, scope).isEmpty())
                assertEquals("$archive!/fixture/Marker\$$field.class", files("fixture/Marker\$$field").single().path)
                assertTrue(files("fixture/Marker\$$absent").isEmpty())
                file
              }
              val before = verify("before", "afterReplacement")
              val count = tracker.modificationCount
              environment.refreshChangedLibraryRoots(ICancelChecker.NOOP)
              assertEquals(count, tracker.modificationCount)
              val time = Files.getLastModifiedTime(archive)
              writeArchive(archive, "afterReplacement")
              Files.setLastModifiedTime(archive, FileTime.fromMillis(time.toMillis() + 4000L))
              environment.refreshChangedLibraryRoots(ICancelChecker.NOOP)
              assertTrue(tracker.modificationCount > count)
              val after = verify("afterReplacement", "before")
              assertNotSame(before, after)
              writeArchive(archive, "before")
              environment.invalidateProjectFiles(archive)
              assertNotSame(after, verify("before", "afterReplacement"))
            }
          } finally {
            environment.close()
          }
        }
      } finally {
        library.artifact = original
        Files.deleteIfExists(archive)
      }
    }
  }

  private fun writeArchive(archive: Path, field: String) {
    JarOutputStream(Files.newOutputStream(archive)).use { out ->
      for (owner in listOf("fixture/Accessor", "fixture/Marker\$$field", "fixture/Envelope", "fixture/Envelope\$Member")) {
        val writer = ClassWriter(0)
        writer.visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC or Opcodes.ACC_FINAL, owner, null, "java/lang/Object", null)
        if (owner == "fixture/Envelope" || owner == "fixture/Envelope\$Member") {
          writer.visitInnerClass("fixture/Envelope\$Member", "fixture/Envelope", "Member", Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC)
        }
        for (name in listOf("before", "afterReplacement")) {
          writer.visitField(Opcodes.ACC_PRIVATE, name, "I", null, null).visitEnd()
        }
        for (name in listOf("getValue", "read$field")) {
          writer.visitMethod(Opcodes.ACC_PUBLIC, name, "()I", null, null).apply {
            if (name == "getValue") {
              when (owner) {
                "fixture/Accessor" -> visitAnnotation("Lfixture/${field}Marker;", false).visitEnd()
                "fixture/Envelope\$Member" -> visitAnnotation("Lfixture/${field}Nested;", true).visitEnd()
              }
            }
            visitCode()
            visitVarInsn(Opcodes.ALOAD, 0)
            visitFieldInsn(Opcodes.GETFIELD, owner, field, "I")
            visitInsn(Opcodes.IRETURN)
            visitMaxs(1, 1)
            visitEnd()
          }
        }
        writer.visitEnd()
        out.putNextEntry(JarEntry("$owner.class"))
        out.write(writer.toByteArray())
        out.closeEntry()
      }
    }
  }
}