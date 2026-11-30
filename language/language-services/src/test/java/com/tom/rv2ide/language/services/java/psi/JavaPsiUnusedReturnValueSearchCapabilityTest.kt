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
import com.tom.rv2ide.language.services.kotlin.backend.analysis.registrar.LiveProjectFiles
import com.tom.rv2ide.language.services.kotlin.backend.analysis.scheduler.AnalysisApiGuard
import com.tom.rv2ide.language.services.kotlin.backend.analysis.source.withJavaDiagnosticProgress
import com.tom.rv2ide.language.services.kotlin.classpath.KotlinProjectClasspathProvider
import com.tom.rv2ide.progress.ICancelChecker
import java.nio.file.Files
import org.jetbrains.kotlin.com.intellij.codeInsight.daemon.impl.UnusedSymbolUtil
import org.jetbrains.kotlin.com.intellij.codeInspection.InspectionManager
import org.jetbrains.kotlin.com.intellij.codeInspection.MakeVoidQuickFix
import org.jetbrains.kotlin.com.intellij.codeInspection.ProblemHighlightType
import org.jetbrains.kotlin.com.intellij.codeInspection.unusedReturnValue.UnusedReturnValue
import org.jetbrains.kotlin.com.intellij.codeInspection.unusedReturnValue.UnusedReturnValueLocalInspection
import org.jetbrains.kotlin.com.intellij.java.JavaBundle
import org.jetbrains.kotlin.com.intellij.openapi.application.ApplicationManager
import org.jetbrains.kotlin.com.intellij.openapi.roots.PackageIndex
import org.jetbrains.kotlin.com.intellij.openapi.util.Computable
import org.jetbrains.kotlin.com.intellij.openapi.vfs.VirtualFileManager
import org.jetbrains.kotlin.com.intellij.psi.PsiMethod
import org.jetbrains.kotlin.com.intellij.psi.PsiModifier
import org.jetbrains.kotlin.com.intellij.psi.PsiReference
import org.jetbrains.kotlin.com.intellij.psi.search.GlobalSearchScope
import org.jetbrains.kotlin.com.intellij.psi.search.LocalSearchScope
import org.jetbrains.kotlin.com.intellij.psi.search.SearchScope
import org.jetbrains.kotlin.com.intellij.psi.search.searches.MethodReferencesSearch
import org.jetbrains.kotlin.com.intellij.psi.util.PsiTreeUtil
import org.jetbrains.kotlin.com.intellij.util.indexing.FileBasedIndex
import org.jetbrains.kotlin.psi.KtOperationExpression
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = BaseApplication::class)
class JavaPsiUnusedReturnValueSearchCapabilityTest {
  @Test
  fun distinguishesDiscardedJavaCallsAndConsumedKotlinOverloads() = checkAcrossFiles(
      targetName = "AcsReturnOverloadTarget",
      members = "public int acsReturnProbe(int n) { return n; } public int acsReturnProbe(boolean b) { return b ? 1 : 0; }",
      parameterTypes = listOf("int"),
      javaAccess = "acsReturnProbe(1)",
      kotlinUse = "target.acsReturnProbe(1)",
      kotlinAnchor = "acsReturnProbe(1)",
      kotlinControl = "target.acsReturnProbe(false)",
  )

  @Test
  fun findsKotlinPropertyReadOfJavaGetter() = checkAcrossFiles(
      targetName = "AcsReturnPropertyTarget",
      members = "public int getAcsReturnCount() { return 1; } public int getAcsOtherCount() { return 2; }" +
          " public static final class Peer { public int getAcsReturnCount() { return 3; } }",
      parameterTypes = emptyList(),
      javaAccess = "getAcsReturnCount()",
      kotlinUse = "target.acsReturnCount",
      kotlinAnchor = "acsReturnCount",
      kotlinControl = "target.acsOtherCount + AcsReturnPropertyTarget.Peer().acsReturnCount",
  )

  @Test
  fun findsPackagePrivateCallsInDiskAndLiveFiles() = checkAcrossFiles(
      targetName = "AcsPackageReturnTarget",
      members = "int acsPackageProbe(int n) { return n; } int acsPackageProbe(boolean b) { return b ? 1 : 0; }",
      parameterTypes = listOf("int"),
      javaAccess = "acsPackageProbe(1)",
      kotlinUse = "target.acsPackageProbe(1)",
      kotlinAnchor = "acsPackageProbe(1)",
      kotlinControl = "target.acsPackageProbe(false)",
      packageScoped = true,
  )

  @Test
  fun findsConsumedKotlinUnaryMinusWithoutAMethodNameInTheCaller() = checkAcrossFiles(
      targetName = "AcsReturnUnaryTarget",
      members = "int unaryMinus() { return 1; }" +
          " public static final class Peer { int unaryMinus() { return 2; } }",
      parameterTypes = emptyList(),
      javaAccess = "unaryMinus()",
      kotlinUse = "-AcsReturnUnaryTarget.Peer() + -target",
      kotlinAnchor = "-target",
      kotlinControl = "0 - -AcsReturnUnaryTarget.Peer() /* -target */",
      localControl = OperatorControl("-AcsReturnUnaryTarget.Peer()", "unaryMinus", "Peer"),
      packageScoped = true,
  )

  @Test
  fun findsKotlinBinaryMinusWithoutCountingOtherReceiversOrOverloads() = checkAcrossFiles(
      targetName = "AcsReturnBinaryTarget",
      members = "int minus(int n) { return n; } int minus(boolean b) { return b ? 1 : 0; }" +
          " public static final class Peer { int minus(int n) { return n; } }",
      parameterTypes = listOf("int"),
      javaAccess = "minus(1)",
      kotlinUse = "(AcsReturnBinaryTarget.Peer() - 2) + (target - 1)",
      kotlinAnchor = "- 1",
      kotlinControl = "(target - true) + (AcsReturnBinaryTarget.Peer() - 2) - -1 /* target - 1 */",
      localControl = OperatorControl("- 2", "minus", "Peer"),
      packageScoped = true,
  )

  @Test
  fun findsKotlinMinusUsedForReassignmentButNotMinusAssign() = checkAcrossFiles(
      targetName = "AcsReturnReassignTarget",
      members = "AcsReturnReassignTarget minus(int n) { return new AcsReturnReassignTarget(); } void minusAssign(boolean b) {}",
      parameterTypes = listOf("int"),
      javaAccess = "minus(1)",
      kotlinUse = "run { var v = target; v -= true; v -= 1; v.hashCode() }",
      kotlinAnchor = "-= 1",
      kotlinControl = "run { var current = target; current -= true; current.hashCode() /* v -= 1 */ }",
      localControl = OperatorControl("-= true", "minusAssign"),
      javaResultSuffix = ".hashCode()",
      packageScoped = true,
  )

  private data class OperatorControl(val anchor: String, val methodName: String, val nestedClass: String? = null)

  private fun checkAcrossFiles(
      targetName: String,
      members: String,
      parameterTypes: List<String>,
      javaAccess: String,
      kotlinUse: String,
      kotlinAnchor: String,
      kotlinControl: String,
      localControl: OperatorControl? = null,
      javaResultSuffix: String = "",
      packageScoped: Boolean = false,
  ) {
    withWorkspace {
      val dir = "app/src/main/java/com/tom/rv2ide/testing/kotlinfixture/app"
      val pkg = "package com.tom.rv2ide.testing.kotlinfixture.app"
      val target = fixturePath("$dir/$targetName.java")
      val javaCaller = fixturePath("$dir/${targetName}Caller.java")
      val kotlinCaller = fixturePath("$dir/${targetName}Client.kt")
      val previous = listOf(target, javaCaller, kotlinCaller).associateWith { if (Files.exists(it)) Files.readAllBytes(it) else null }
      val targetText = """
          $pkg;
          public final class $targetName {
            $members
            public int acsNeverCalled() { return 0; }
            void discardHere() { this.$javaAccess; }
          }
      """.trimIndent()
      val localUse = targetText.indexOf("this.$javaAccess") + "this.".length
      val javaBody = "target.$javaAccess; return 0;"
      val javaDisk = "$pkg; class ${targetName}Caller { int read($targetName target) { $javaBody } }"
      val javaUsed = javaDisk.replace(javaBody, "return target.$javaAccess$javaResultSuffix;")
      val kotlinPrefix = "$pkg\nfun read$targetName(target: $targetName): Int = "
      val kotlinDisk = "${kotlinPrefix}0\n"
      val kotlinUsed = "$kotlinPrefix$kotlinUse\n"
      val kotlinOther = "$kotlinPrefix$kotlinControl\n"
      try {
        Files.write(target, targetText.toByteArray())
        Files.write(javaCaller, javaDisk.toByteArray())
        Files.write(kotlinCaller, kotlinDisk.toByteArray())
        openDocument(target, targetText, version = 1, revision = 4001L)
        prepareAnalysisPaths()
        runAnalysis {
          val env = LiveAnalysisEnvironment(KotlinProjectClasspathProvider(workspace), analysisApiJar())
          try {
            val started = env.start()
            assertTrue(env.startFailure?.stackTraceToString(), started)
            fun <T> read(action: () -> T): T = AnalysisApiGuard.withAccess(ICancelChecker.NOOP) {
              ApplicationManager.getApplication().runReadAction(Computable {
                env.project.analysisRead {
                  withJavaDiagnosticProgress(ICancelChecker.NOOP) {
                    (FileBasedIndex.getInstance() as LiveFileBasedIndex).withIdQueryCache(action)
                  }
                }
              })
            }
            val local = read { UnusedReturnValue().sharedLocalInspectionTool as UnusedReturnValueLocalInspection }
            assertEquals("UnusedReturnValue", local.shortName)
            assertTrue(local.runForWholeFile())
            fun verify(
                phase: String, javaText: String, kotlinText: String, kotlinHit: Boolean, report: Boolean,
                control: OperatorControl? = null,
            ) = read {
              val file = requireNotNull(env.javaFiles.currentFile(target, 1, 4001L))
              val method = file.classes.single().findMethodsByName(javaAccess.substringBefore('('), false)
                  .single { it.parameterList.parameters.map { p -> p.type.canonicalText } == parameterTypes }
              val hits = mutableSetOf<Pair<String, Int>>()
              val complete = UnusedSymbolUtil.processUsages(env.project, file, method, null) { usage ->
                hits.add(requireNotNull(usage.file).name to usage.navigationOffset)
                true
              }
              assertTrue("$phase: usage search stopped: $hits", complete)
              if (packageScoped) {
                assertTrue("$phase: target must remain package-private", method.hasModifierProperty(PsiModifier.PACKAGE_LOCAL))
                val diskCaller = requireNotNull(VirtualFileManager.getInstance().findFileByNioPath(javaCaller))
                val directory = requireNotNull(diskCaller.parent)
                val dirs = PackageIndex.getInstance(env.project).getDirectoriesByPackageName(file.packageName, true)
                assertTrue("$phase: ${directory.url} missing from ${file.packageName}", directory in dirs)
                val scope = method.useScope as GlobalSearchScope
                val javaView = env.javaFiles.currentFile(javaCaller)?.viewProvider?.virtualFile ?: diskCaller
                val kotlinView = requireNotNull(env.sourceRegistry.virtualFile(kotlinCaller))
                for (candidate in listOf(file.viewProvider.virtualFile, diskCaller, javaView, kotlinView)) {
                  assertEquals("$phase: parent of ${candidate.url}", directory, candidate.parent)
                  assertTrue("$phase: use scope excludes ${candidate.url}", scope.contains(candidate))
                }
                assertFalse("$phase: use scope includes the parent package", scope.contains(requireNotNull(directory.parent)))
              }
              val expected = buildSet {
                add(target.fileName.toString() to localUse)
                add(javaCaller.fileName.toString() to javaText.indexOf(javaAccess))
                if (kotlinHit) {
                  val offset = kotlinText.indexOf(kotlinAnchor)
                  val caller = requireNotNull(env.liveIndex.getCurrentKtFile(kotlinCaller))
                  val reference = requireNotNull(caller.findReferenceAt(offset)) { "$phase: no Kotlin reference at $offset" }
                  assertTrue("$phase: Kotlin reference at $offset must target ${method.name}", reference.isReferenceTo(method))
                  add(kotlinCaller.fileName.toString() to offset)
                }
              }
              val problems = local.checkMethod(method, InspectionManager.getInstance(env.project), true)
              assertEquals("$phase: official usage locations (local descriptors=${problems?.size ?: 0})", expected, hits)
              if (report) {
                assertEquals("$phase: local descriptors", 1, problems?.size ?: 0)
                val problem = requireNotNull(problems).single()
                assertSame(phase, method.nameIdentifier, problem.psiElement)
                assertEquals(phase, JavaBundle.message("inspection.unused.return.value.problem.descriptor"), problem.descriptionTemplate)
                assertEquals(phase, ProblemHighlightType.GENERIC_ERROR_OR_WARNING, problem.highlightType)
                assertTrue(phase, requireNotNull(problem.fixes).single() is MakeVoidQuickFix)
              } else {
                assertNull("$phase: consumed result must not be reported", problems)
              }
              if (control != null) {
                val caller = requireNotNull(env.liveIndex.getCurrentKtFile(kotlinCaller))
                val controlOffset = kotlinText.indexOf(control.anchor)
                val controlRef = requireNotNull(caller.findReferenceAt(controlOffset)) { "$phase: no control reference at $controlOffset" }
                val owner = file.classes.single()
                val controlOwner = control.nestedClass?.let { requireNotNull(owner.findInnerClassByName(it, false)) } ?: owner
                val controlMethod = controlOwner.findMethodsByName(control.methodName, false).single()
                assertTrue("$phase: ${control.anchor} must resolve to ${controlOwner.name}.${controlMethod.name}", controlRef.isReferenceTo(controlMethod))
                fun expressionScope(ref: PsiReference) = LocalSearchScope(
                    requireNotNull(PsiTreeUtil.getParentOfType(ref.element, KtOperationExpression::class.java, false))
                )
                fun offsets(candidate: PsiMethod, scope: SearchScope): List<Int> =
                    MethodReferencesSearch.search(candidate, scope, true).findAll().map { ref ->
                      assertSame("$phase: reference outside caller", caller, ref.element.containingFile)
                      ref.element.textRange.startOffset + ref.rangeInElement.startOffset
                    }
                assertEquals("$phase: reverse search for ${controlMethod.name}", listOf(controlOffset),
                    offsets(controlMethod, GlobalSearchScope.fileScope(caller)))
                assertTrue("$phase: control expression scope leaked target", offsets(method, expressionScope(controlRef)).isEmpty())
                if (kotlinHit) {
                  val offset = kotlinText.indexOf(kotlinAnchor)
                  val targetRef = requireNotNull(caller.findReferenceAt(offset))
                  assertEquals("$phase: target expression scope", listOf(offset), offsets(method, expressionScope(targetRef)))
                }
              }
            }

            verify("Java discard", javaDisk, kotlinDisk, kotlinHit = false, report = true)
            read {
              val file = requireNotNull(env.javaFiles.currentFile(target, 1, 4001L))
              val unused = file.classes.single().findMethodsByName("acsNeverCalled", false).single()
              assertNull("No usages is not an ignored return value", local.checkMethod(unused, InspectionManager.getInstance(env.project), true))
            }
            openDocument(javaCaller, javaUsed, version = 1, revision = 4002L)
            val previousJavaView = try {
              env.javaFiles.refresh(javaCaller)
              verify("Java return", javaUsed, kotlinDisk, kotlinHit = false, report = false)
              read { requireNotNull(env.javaFiles.currentFile(javaCaller, 1, 4002L)).viewProvider.virtualFile }
            } finally {
              closeDocument(javaCaller)
            }
            env.javaFiles.refresh(javaCaller)
            read {
              val files = env.project.getService(LiveProjectFiles::class.java)
              val disk = requireNotNull(VirtualFileManager.getInstance().findFileByNioPath(javaCaller))
              assertFalse("Closed Java overlay must leave the file index", files.contains(previousJavaView))
              assertTrue("Closed Java caller must use its disk file", files.contains(disk))
            }
            verify("Java caller closed", javaDisk, kotlinDisk, kotlinHit = false, report = true)

            openDocument(kotlinCaller, kotlinUsed, version = 1, revision = 4003L)
            try {
              env.liveIndex.refreshCurrentKtFile(kotlinCaller)
              verify("Kotlin return: $kotlinUse", javaDisk, kotlinUsed, kotlinHit = true, report = false, control = localControl)
              val previousKotlinView = read { requireNotNull(env.sourceRegistry.virtualFile(kotlinCaller)) }
              changeDocument(kotlinCaller, kotlinUsed, kotlinOther, version = 2, revision = 4004L)
              env.liveIndex.applyDocumentEdit(kotlinCaller, null)
              verify("Kotlin control: $kotlinControl", javaDisk, kotlinOther, kotlinHit = false, report = true, control = localControl)
              read {
                assertNull("Replaced Kotlin overlay must not resolve to the new PSI", env.liveIndex.getKtFile(previousKotlinView))
              }
            } finally {
              closeDocument(kotlinCaller)
            }
            assertEquals(targetText, Files.readAllBytes(target).decodeToString())
            assertEquals(javaDisk, Files.readAllBytes(javaCaller).decodeToString())
            assertEquals(kotlinDisk, Files.readAllBytes(kotlinCaller).decodeToString())
          } finally {
            env.close()
          }
        }
      } finally {
        closeDocument(target)
        for ((path, bytes) in previous) {
          if (bytes == null) Files.deleteIfExists(path) else Files.write(path, bytes)
        }
      }
    }
  }
}
