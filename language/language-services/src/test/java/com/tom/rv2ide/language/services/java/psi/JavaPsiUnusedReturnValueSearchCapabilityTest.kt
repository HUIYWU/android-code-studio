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
import org.jetbrains.kotlin.com.intellij.codeInsight.daemon.impl.UnusedSymbolUtil
import org.jetbrains.kotlin.com.intellij.codeInspection.InspectionManager
import org.jetbrains.kotlin.com.intellij.codeInspection.MakeVoidQuickFix
import org.jetbrains.kotlin.com.intellij.codeInspection.ProblemHighlightType
import org.jetbrains.kotlin.com.intellij.codeInspection.unusedReturnValue.UnusedReturnValue
import org.jetbrains.kotlin.com.intellij.codeInspection.unusedReturnValue.UnusedReturnValueLocalInspection
import org.jetbrains.kotlin.com.intellij.java.JavaBundle
import org.jetbrains.kotlin.com.intellij.openapi.application.ApplicationManager
import org.jetbrains.kotlin.com.intellij.openapi.util.Computable
import org.jetbrains.kotlin.com.intellij.util.indexing.FileBasedIndex
import org.junit.Assert.assertEquals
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
      kotlinAccess = "acsReturnProbe(1)",
      kotlinControl = "acsReturnProbe(false)",
  )

  @Test
  fun findsKotlinPropertyReadOfJavaGetter() = checkAcrossFiles(
      targetName = "AcsReturnPropertyTarget",
      members = "public int getAcsReturnCount() { return 1; } public int getAcsOtherCount() { return 2; }" +
          " public static final class Peer { public int getAcsReturnCount() { return 3; } }",
      parameterTypes = emptyList(),
      javaAccess = "getAcsReturnCount()",
      kotlinAccess = "acsReturnCount",
      kotlinControl = "acsOtherCount + AcsReturnPropertyTarget.Peer().acsReturnCount",
  )

  private fun checkAcrossFiles(
      targetName: String,
      members: String,
      parameterTypes: List<String>,
      javaAccess: String,
      kotlinAccess: String,
      kotlinControl: String,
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
      val javaUsed = javaDisk.replace(javaBody, "return target.$javaAccess;")
      val kotlinPrefix = "$pkg\nfun read$targetName(target: $targetName): Int = "
      val kotlinDisk = "${kotlinPrefix}0\n"
      val kotlinUsed = "${kotlinPrefix}target.$kotlinAccess\n"
      val kotlinOther = "${kotlinPrefix}target.$kotlinControl\n"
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
            fun verify(phase: String, javaText: String, kotlinText: String, kotlinHit: Boolean, report: Boolean) = read {
              val file = requireNotNull(env.javaFiles.currentFile(target, 1, 4001L))
              val method = file.classes.single().findMethodsByName(javaAccess.substringBefore('('), false)
                  .single { it.parameterList.parameters.map { p -> p.type.canonicalText } == parameterTypes }
              val hits = mutableSetOf<Pair<String, Int>>()
              val complete = UnusedSymbolUtil.processUsages(env.project, file, method, null) { usage ->
                hits.add(requireNotNull(usage.file).name to usage.navigationOffset)
                true
              }
              assertTrue("$phase: usage search stopped: $hits", complete)
              val expected = buildSet {
                add(target.fileName.toString() to localUse)
                add(javaCaller.fileName.toString() to javaText.indexOf(javaAccess))
                if (kotlinHit) {
                  val offset = kotlinText.indexOf(kotlinAccess)
                  val caller = requireNotNull(env.liveIndex.getCurrentKtFile(kotlinCaller))
                  val reference = requireNotNull(caller.findReferenceAt(offset)) { "$phase: no Kotlin reference at $offset" }
                  assertTrue("$phase: Kotlin reference at $offset must target ${method.name}", reference.isReferenceTo(method))
                  add(kotlinCaller.fileName.toString() to offset)
                }
              }
              assertEquals("$phase: official usage locations", expected, hits)
              val problems = local.checkMethod(method, InspectionManager.getInstance(env.project), true)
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
            }

            verify("Java discard", javaDisk, kotlinDisk, kotlinHit = false, report = true)
            read {
              val file = requireNotNull(env.javaFiles.currentFile(target, 1, 4001L))
              val unused = file.classes.single().findMethodsByName("acsNeverCalled", false).single()
              assertNull("No usages is not an ignored return value", local.checkMethod(unused, InspectionManager.getInstance(env.project), true))
            }
            openDocument(javaCaller, javaUsed, version = 1, revision = 4002L)
            try {
              env.javaFiles.refresh(javaCaller)
              verify("Java return", javaUsed, kotlinDisk, kotlinHit = false, report = false)
            } finally {
              closeDocument(javaCaller)
            }
            env.javaFiles.refresh(javaCaller)
            verify("Java caller closed", javaDisk, kotlinDisk, kotlinHit = false, report = true)

            openDocument(kotlinCaller, kotlinUsed, version = 1, revision = 4003L)
            try {
              env.liveIndex.refreshCurrentKtFile(kotlinCaller)
              verify("Kotlin return: $kotlinAccess", javaDisk, kotlinUsed, kotlinHit = true, report = false)
              changeDocument(kotlinCaller, kotlinUsed, kotlinOther, version = 2, revision = 4004L)
              env.liveIndex.applyDocumentEdit(kotlinCaller, null)
              verify("Kotlin control: $kotlinControl", javaDisk, kotlinOther, kotlinHit = false, report = true)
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
