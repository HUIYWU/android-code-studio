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
import org.jetbrains.kotlin.analysis.api.analyze
import org.jetbrains.kotlin.analysis.api.components.resolveToCall
import org.jetbrains.kotlin.analysis.api.resolution.KaCompoundArrayAccessCall
import org.jetbrains.kotlin.analysis.api.resolution.KaFunctionCall
import org.jetbrains.kotlin.analysis.api.resolution.successfulCallOrNull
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
import org.jetbrains.kotlin.com.intellij.psi.PsiFile
import org.jetbrains.kotlin.com.intellij.psi.PsiMethod
import org.jetbrains.kotlin.com.intellij.psi.PsiModifier
import org.jetbrains.kotlin.com.intellij.psi.PsiReference
import org.jetbrains.kotlin.com.intellij.psi.search.GlobalSearchScope
import org.jetbrains.kotlin.com.intellij.psi.search.LocalSearchScope
import org.jetbrains.kotlin.com.intellij.psi.search.PsiSearchHelper
import org.jetbrains.kotlin.com.intellij.psi.search.SearchScope
import org.jetbrains.kotlin.com.intellij.psi.search.searches.MethodReferencesSearch
import org.jetbrains.kotlin.com.intellij.psi.util.PsiTreeUtil
import org.jetbrains.kotlin.com.intellij.util.indexing.FileBasedIndex
import org.jetbrains.kotlin.idea.references.KtArrayAccessReference
import org.jetbrains.kotlin.idea.references.KtDestructuringDeclarationReference
import org.jetbrains.kotlin.idea.references.KtForLoopInReference
import org.jetbrains.kotlin.idea.references.KtInvokeFunctionReference
import org.jetbrains.kotlin.idea.references.KtPropertyDelegationMethodsReference
import org.jetbrains.kotlin.psi.KtArrayAccessExpression
import org.jetbrains.kotlin.psi.KtBinaryExpression
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtClass
import org.jetbrains.kotlin.psi.KtDestructuringDeclarationEntry
import org.jetbrains.kotlin.psi.KtFile
import org.jetbrains.kotlin.psi.KtForExpression
import org.jetbrains.kotlin.psi.KtImportDirective
import org.jetbrains.kotlin.psi.KtNamedFunction
import org.jetbrains.kotlin.psi.KtOperationExpression
import org.jetbrains.kotlin.psi.KtPropertyDelegate
import org.jetbrains.kotlin.psi.KtWhenConditionInRange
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

  @Test
  fun findsKotlinIndexedGetAndSetWithoutCountingOtherOverloads() = checkAcrossFiles(
      targetName = "AcsReturnIndexTarget",
      members = "int get(int i) { return i; } int get(boolean b) { return b ? 1 : 0; } void set(int i, int value) {}" +
          " public static final class Peer { int get(int i) { return i; } }",
      parameterTypes = listOf("int"),
      javaAccess = "get(1)",
      kotlinUse = "run { target[4] = 7; AcsReturnIndexTarget.Peer()[2] + target[1] }",
      kotlinAnchor = "[1]",
      kotlinControl = "run { val peer = AcsReturnIndexTarget.Peer()[2]; target[4] = 8; peer + target[true] /* target[1] */ }",
      kotlinUsageAnchor = "target[1]",
      localControl = OperatorControl("[4]", "set", usageAnchor = "target[4]"),
      packageScoped = true,
  )

  @Test
  fun findsKotlinComparisonsForTheExactJavaCompareToOverload() = checkAcrossFiles(
      targetName = "AcsReturnCompareTarget",
      members = "int compareTo(int n) { return n; } int compareTo(boolean b) { return b ? 1 : 0; }" +
          " public static final class Peer { int compareTo(int n) { return n; } }",
      parameterTypes = listOf("int"),
      javaAccess = "compareTo(1)",
      kotlinUse = "if (AcsReturnCompareTarget.Peer() < 7 && target < 1 && target > 2 && target <= 3 && target >= 4) 1 else 0",
      kotlinAnchor = "< 1",
      kotlinControl = "if (target >= false || AcsReturnCompareTarget.Peer() < 7) 1 else 0 /* target < 1 */",
      kotlinAdditionalAnchors = listOf("> 2", "<= 3", ">= 4"),
      localControl = OperatorControl("< 7", "compareTo", "Peer"),
      packageScoped = true,
  )

  @Test
  fun findsKotlinStructuralEqualityForTheExactJavaEqualsOverride() = withWorkspace {
    val name = "AcsReturnEqualityTarget"
    val dir = "app/src/main/java/com/tom/rv2ide/testing/kotlinfixture/app"
    val pkg = "package com.tom.rv2ide.testing.kotlinfixture.app"
    val target = fixturePath("$dir/$name.java")
    val caller = fixturePath("$dir/${name}Client.kt")
    val previous = listOf(target, caller).associateWith { if (Files.exists(it)) Files.readAllBytes(it) else null }
    val javaReference = "equals((Object) this)"
    val javaDisk = """
        $pkg;
        public final class $name {
          @Override public boolean equals(Object other) { return this == other; }
          @Override public int hashCode() { return 1; }
          public boolean equals($name other) { return false; }
          void discard() { }
          public static final class Peer {
            @Override public boolean equals(Object other) { return this == other; }
            @Override public int hashCode() { return 2; }
          }
        }
    """.trimIndent()
    val javaText = javaDisk.replace("void discard() { }", "void discard() { this.$javaReference; }")
    val javaOffsets = listOf(javaText.indexOf(javaReference))
    val kotlinControl = """
        $pkg
        fun equalityControls(target: $name?, sameType: $name, peer: $name.Peer, other: Any?): Boolean {
          val peerEquals = peer == other
          val reversed = other == target
          val identical = target === sameType
          val notIdentical = target !== sameType
          val leftNull = null == target
          val rightNull = target != (null)
          val explicit = target?.equals(sameType) ?: false
          return peerEquals || reversed || identical || notIdentical || leftNull || rightNull || explicit
        }
    """.trimIndent() + "\n"
    val kotlinUsed = kotlinControl +
        "fun equalityTargets(target: $name?, operand: $name, other: Any?): Boolean = target == operand || target != other\n"
    try {
      Files.write(target, javaDisk.toByteArray())
      Files.write(caller, kotlinControl.toByteArray())
      openDocument(target, javaText, version = 1, revision = 4011L)
      prepareAnalysisPaths()
      runAnalysis {
        val env = LiveAnalysisEnvironment(KotlinProjectClasspathProvider(workspace), analysisApiJar())
        try {
          val started = env.start()
          assertTrue(env.startFailure?.stackTraceToString(), started)
          fun <T> read(action: () -> T): T = readSearch(env, action)
          fun verify(text: String, expected: List<Int>) = read {
            val javaFile = requireNotNull(env.javaFiles.currentFile(target, 1, 4011L))
            val owner = javaFile.classes.single()
            val methods = owner.findMethodsByName("equals", false)
            val targetEquals = methods.single { it.parameterList.parameters.single().type.canonicalText == "java.lang.Object" }
            val overload = methods.single { it !== targetEquals }
            val peer = requireNotNull(owner.findInnerClassByName("Peer", false)).findMethodsByName("equals", false).single()
            val ktFile = requireNotNull(env.liveIndex.getCurrentKtFile(caller))
            val fileScope = GlobalSearchScope.fileScope(ktFile)
            fun offsets(method: PsiMethod, scope: SearchScope, containingFile: PsiFile = ktFile): List<Int> =
                MethodReferencesSearch.search(method, scope, true).findAll().map { ref ->
                  assertSame("Reference to ${method.name} escaped $scope", containingFile, ref.element.containingFile)
                  assertTrue("Reference must target ${method.containingClass?.name}.${method.name}", ref.isReferenceTo(method))
                  ref.element.textRange.startOffset + ref.rangeInElement.startOffset
                }.sorted()
            fun operatorScope(offset: Int, method: PsiMethod): LocalSearchScope {
              val ref = requireNotNull(ktFile.findReferenceAt(offset))
              assertTrue("Forward reference at $offset must target ${method.containingClass?.name}.${method.name}", ref.isReferenceTo(method))
              return LocalSearchScope(ref.element.parent as KtBinaryExpression)
            }
            val peerOffset = text.indexOf("== other")
            val peerScope = operatorScope(peerOffset, peer)
            assertEquals(listOf(peerOffset), offsets(peer, peerScope))
            assertTrue("Peer scope must not leak the target override", offsets(targetEquals, peerScope).isEmpty())
            for (offset in expected) {
              val scope = operatorScope(offset, targetEquals)
              assertEquals(listOf(offset), offsets(targetEquals, scope))
              assertTrue("Target scope must not leak the peer override", offsets(peer, scope).isEmpty())
            }
            assertEquals("Only structural operators on the target", expected, offsets(targetEquals, fileScope))
            assertEquals("The explicit call stays searchable in the Java overlay", javaOffsets,
                offsets(targetEquals, GlobalSearchScope.fileScope(javaFile), javaFile))
            val discard = owner.findMethodsByName("discard", false).single()
            assertEquals("The explicit call stays searchable in the Java local scope", javaOffsets,
                offsets(targetEquals, LocalSearchScope(discard), javaFile))
            assertEquals("The overload is used only by the explicit call", listOf(text.indexOf("equals(sameType)")), offsets(overload, fileScope))
            assertEquals("The peer's own structural comparison", listOf(peerOffset), offsets(peer, fileScope))
            assertTrue("Expected an Object.equals override", targetEquals.findSuperMethods().any { it.containingClass?.qualifiedName == "java.lang.Object" })
            val local = UnusedReturnValue().sharedLocalInspectionTool as UnusedReturnValueLocalInspection
            assertNull("UnusedReturnValue excludes overrides", local.checkMethod(targetEquals, InspectionManager.getInstance(env.project), true))
          }
          openDocument(caller, kotlinUsed, version = 1, revision = 4012L)
          try {
            env.liveIndex.refreshCurrentKtFile(caller)
            verify(kotlinUsed, listOf(kotlinUsed.indexOf("== operand"), kotlinUsed.indexOf("!= other")))
            val previousView = read { requireNotNull(env.sourceRegistry.virtualFile(caller)) }
            changeDocument(caller, kotlinUsed, kotlinControl, version = 2, revision = 4013L)
            env.liveIndex.applyDocumentEdit(caller, null)
            verify(kotlinControl, emptyList())
            read { assertNull(env.liveIndex.getKtFile(previousView)) }
          } finally {
            closeDocument(caller)
          }
          assertEquals(javaDisk, Files.readAllBytes(target).decodeToString())
          assertEquals(kotlinControl, Files.readAllBytes(caller).decodeToString())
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

  @Test
  fun findsKotlinImportAliasesForTheExactJavaStaticOverload() = withWorkspace {
    val name = "AcsReturnAliasTarget"
    val methodName = "acsAliasProbe"
    val pkg = "com.tom.rv2ide.testing.kotlinfixture.app"
    val dir = "app/src/main/java/${pkg.replace('.', '/')}"
    val target = fixturePath("$dir/$name.java")
    val caller = fixturePath("$dir/${name}Client.kt")
    val previous = listOf(target, caller).associateWith { if (Files.exists(it)) Files.readAllBytes(it) else null }
    val javaText = """
        package $pkg;
        public final class $name {
          public static int $methodName(int value) { return value; }
          public static int $methodName(boolean value) { return value ? 1 : 0; }
          void discard() { $methodName(1); }
          public static final class Peer {
            public static int $methodName(int value) { return value + 1; }
          }
        }
    """.trimIndent()
    val kotlinDisk = """
        package $pkg
        import $pkg.$name.Peer.$methodName as liveAlias
        fun aliasResult(): Int = liveAlias(1)
    """.trimIndent() + "\n"
    val kotlinUsed = """
        package $pkg
        import $pkg.$name.$methodName as liveAlias
        import $pkg.$name.Peer.$methodName as peerAlias
        fun aliasResult(): Int = liveAlias(1)
        fun aliasOverload(): Int = liveAlias(false)
        fun aliasPeer(): Int = peerAlias(2)
        fun aliasShadow(): Int {
          fun liveAlias(value: Int): Int = value
          return liveAlias(3)
        }
    """.trimIndent() + "\n"
    try {
      Files.write(target, javaText.toByteArray())
      Files.write(caller, kotlinDisk.toByteArray())
      openDocument(target, javaText, version = 1, revision = 4021L)
      prepareAnalysisPaths()
      runAnalysis {
        val env = LiveAnalysisEnvironment(KotlinProjectClasspathProvider(workspace), analysisApiJar())
        try {
          val started = env.start()
          assertTrue(env.startFailure?.stackTraceToString(), started)
          val inspection = UnusedReturnValue().sharedLocalInspectionTool as UnusedReturnValueLocalInspection
          fun verify(text: String, hasTargetCall: Boolean) = readSearch(env) {
            val javaFile = requireNotNull(env.javaFiles.currentFile(target, 1, 4021L))
            val owner = javaFile.classes.single()
            val methods = owner.findMethodsByName(methodName, false)
            val exact = methods.single { it.parameterList.parameters.single().type.canonicalText == "int" }
            val overload = methods.single { it !== exact }
            val peer = requireNotNull(owner.findInnerClassByName("Peer", false)).findMethodsByName(methodName, false).single()
            val ktFile = requireNotNull(env.liveIndex.getCurrentKtFile(caller))
            val fileScope = GlobalSearchScope.fileScope(ktFile)
            fun offsets(method: PsiMethod, scope: SearchScope): List<Int> =
                MethodReferencesSearch.search(method, scope, true).findAll().mapNotNull { ref ->
                  assertSame("Reference escaped $scope", ktFile, ref.element.containingFile)
                  assertTrue("Reference must target ${method.containingClass?.name}.${method.name}", ref.isReferenceTo(method))
                  if (PsiTreeUtil.getParentOfType(ref.element, KtImportDirective::class.java) != null) null
                  else ref.element.textRange.startOffset + ref.rangeInElement.startOffset
                }.sorted()
            fun verifyCall(anchor: String, expected: PsiMethod?) {
              val offset = text.indexOf(anchor)
              val ref = requireNotNull(ktFile.findReferenceAt(offset)) { "No reference at $anchor" }
              val scope = LocalSearchScope(ref.element.parent as KtCallExpression)
              for (candidate in listOf(exact, overload, peer)) {
                assertEquals("Forward reference at $anchor to $candidate", candidate === expected, ref.isReferenceTo(candidate))
                assertEquals("Local references at $anchor to $candidate",
                    if (candidate === expected) listOf(offset) else emptyList(), offsets(candidate, scope))
              }
            }
            verifyCall("liveAlias(1)", if (hasTargetCall) exact else peer)
            if (hasTargetCall) {
              verifyCall("liveAlias(false)", overload)
              verifyCall("peerAlias(2)", peer)
              verifyCall("liveAlias(3)", null)
            }
            val expected = if (hasTargetCall) listOf(text.indexOf("liveAlias(1)")) else emptyList()
            assertEquals("Only the call to the exact overload", expected, offsets(exact, fileScope))
            assertEquals(if (hasTargetCall) listOf(text.indexOf("liveAlias(false)")) else emptyList(), offsets(overload, fileScope))
            assertEquals(listOf(text.indexOf(if (hasTargetCall) "peerAlias(2)" else "liveAlias(1)")), offsets(peer, fileScope))

            val usages = mutableListOf<Int>()
            assertTrue(UnusedSymbolUtil.processUsages(env.project, javaFile, exact, null) { usage ->
              val element = usage.element
              if (element?.containingFile === ktFile && PsiTreeUtil.getParentOfType(element, KtImportDirective::class.java) == null) {
                usages.add(usage.navigationOffset)
              }
              true
            })
            assertEquals("Official usage search must return the alias call, not just the import", expected, usages.sorted())
            val problems = inspection.checkMethod(exact, InspectionManager.getInstance(env.project), true)
            if (hasTargetCall) assertNull("The alias consumes the result", problems)
            else assertSame(exact.nameIdentifier, requireNotNull(problems).single().psiElement)
          }
          verify(kotlinDisk, hasTargetCall = false)
          openDocument(caller, kotlinUsed, version = 1, revision = 4022L)
          try {
            env.liveIndex.refreshCurrentKtFile(caller)
            verify(kotlinUsed, hasTargetCall = true)
            changeDocument(caller, kotlinUsed, kotlinDisk, version = 2, revision = 4023L)
            env.liveIndex.applyDocumentEdit(caller, null)
            verify(kotlinDisk, hasTargetCall = false)
          } finally {
            closeDocument(caller)
          }
          assertEquals(javaText, Files.readAllBytes(target).decodeToString())
          assertEquals(kotlinDisk, Files.readAllBytes(caller).decodeToString())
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

  @Test
  fun findsKotlinCallsToOverridesOfTheExactJavaBaseMethod() = withWorkspace {
    val name = "AcsReturnOverrideTarget"
    val methodName = "acsOverrideProbe"
    val pkg = "com.tom.rv2ide.testing.kotlinfixture.app"
    val dir = "app/src/main/java/${pkg.replace('.', '/')}"
    val target = fixturePath("$dir/$name.java")
    val caller = fixturePath("$dir/${name}Client.kt")
    val previous = listOf(target, caller).associateWith { if (Files.exists(it)) Files.readAllBytes(it) else null }
    val javaText = """
        package $pkg;
        public class $name<T> {
          public int $methodName(T value) { return 1; }
          public int $methodName(int value) { return value; }
          void discard(T value) {
            $methodName(value);
            new JavaChild().$methodName("java");
          }
          public static final class JavaChild extends $name<String> {
            @Override public int $methodName(String value) { return value.length(); }
          }
        }
    """.trimIndent()
    val javaOffsets = listOf(javaText.indexOf("$methodName(value);"), javaText.indexOf("$methodName(\"java\")"))
    val kotlinDisk = """
        package $pkg
        open class AcsOverrideMiddle : $name<String>() {
          override fun $methodName(value: String): Int = value.length
        }
        class AcsOverrideLeaf : AcsOverrideMiddle() {
          override fun $methodName(value: String): Int = value.length + 1
          override fun $methodName(value: Int): Int = value + 1
        }
        open class AcsOverridePeerBase {
          open fun $methodName(value: String): Int = value.length
        }
        class AcsOverridePeer : AcsOverridePeerBase() {
          override fun $methodName(value: String): Int = value.length + 2
        }
        fun overrideControls(leaf: AcsOverrideLeaf, peer: AcsOverridePeer): Int =
          leaf.$methodName(1) + peer.$methodName("peer")
    """.trimIndent() + "\n"
    val kotlinUsed = kotlinDisk +
        "fun overrideResult(leaf: AcsOverrideLeaf): Int = leaf.$methodName(\"target\")\n" +
        "fun overrideReference(leaf: AcsOverrideLeaf): (String) -> Int = leaf::$methodName\n"
    try {
      Files.write(target, javaText.toByteArray())
      Files.write(caller, kotlinDisk.toByteArray())
      openDocument(target, javaText, version = 1, revision = 4031L)
      prepareAnalysisPaths()
      runAnalysis {
        val env = LiveAnalysisEnvironment(KotlinProjectClasspathProvider(workspace), analysisApiJar())
        try {
          val started = env.start()
          assertTrue(env.startFailure?.stackTraceToString(), started)
          val inspection = UnusedReturnValue().sharedLocalInspectionTool as UnusedReturnValueLocalInspection
          fun verify(text: String, hasTargetUsage: Boolean) = readSearch(env) {
            val javaFile = requireNotNull(env.javaFiles.currentFile(target, 1, 4031L))
            val methods = javaFile.classes.single().findMethodsByName(methodName, false)
            val overload = methods.single { it.parameterList.parameters.single().type.canonicalText == "int" }
            val targetMethod = methods.single { it !== overload }
            val ktFile = requireNotNull(env.liveIndex.getCurrentKtFile(caller))
            val fileScope = GlobalSearchScope.fileScope(ktFile)
            fun offsets(method: PsiMethod, scope: SearchScope, file: PsiFile = ktFile): List<Int> =
                MethodReferencesSearch.search(method, scope, true).findAll().map { ref ->
                  assertSame("Reference escaped $scope", file, ref.element.containingFile)
                  ref.element.textRange.startOffset + ref.rangeInElement.startOffset
                }.sorted()
            fun verifyKotlinReference(offset: Int, owner: String, expected: PsiMethod?) {
              val ref = requireNotNull(ktFile.findReferenceAt(offset)) { "No reference at $offset" }
              val declaration = ref.resolve() as KtNamedFunction
              assertEquals(owner, PsiTreeUtil.getParentOfType(declaration, KtClass::class.java)?.name)
              assertSame(ktFile, declaration.containingFile)
              val scope = LocalSearchScope(ref.element.parent)
              for (candidate in listOf(targetMethod, overload)) {
                assertFalse("The Kotlin reference resolves to an override, not the Java declaration", ref.isReferenceTo(candidate))
                val hits = MethodReferencesSearch.search(candidate, scope, true).findAll()
                assertEquals("Inexact search at $offset for $candidate", if (candidate === expected) 1 else 0, hits.size)
                for (hit in hits) {
                  assertSame(ref.element, hit.element)
                  assertEquals(ref.rangeInElement, hit.rangeInElement)
                  assertSame("Reverse search must keep the original Kotlin target", declaration, hit.resolve())
                }
              }
            }
            val overloadOffset = text.indexOf("$methodName(1)")
            verifyKotlinReference(overloadOffset, "AcsOverrideLeaf", overload)
            verifyKotlinReference(text.indexOf("$methodName(\"peer\")"), "AcsOverridePeer", null)
            val expected = if (hasTargetUsage) {
              listOf(text.indexOf("$methodName(\"target\")"), text.indexOf("::$methodName") + 2).onEach { offset ->
                verifyKotlinReference(offset, "AcsOverrideLeaf", targetMethod)
              }
            } else emptyList()
            assertEquals(expected, offsets(targetMethod, fileScope))
            assertEquals(listOf(overloadOffset), offsets(overload, fileScope))
            assertEquals("Both direct and overriding Java calls remain searchable", javaOffsets,
                offsets(targetMethod, GlobalSearchScope.fileScope(javaFile), javaFile))

            val usages = mutableSetOf<Pair<PsiFile, Int>>()
            assertTrue(UnusedSymbolUtil.processUsages(env.project, javaFile, targetMethod, null) { usage ->
              usages.add(requireNotNull(usage.file) to usage.navigationOffset)
              true
            })
            assertEquals(javaOffsets.map { javaFile to it }.toSet() + expected.map { ktFile to it }, usages)
            val problems = inspection.checkMethod(targetMethod, InspectionManager.getInstance(env.project), true)
            if (hasTargetUsage) assertNull("The Kotlin override usages consume the return value", problems)
            else assertSame(targetMethod.nameIdentifier, requireNotNull(problems).single().psiElement)
          }
          verify(kotlinDisk, hasTargetUsage = false)
          openDocument(caller, kotlinUsed, version = 1, revision = 4032L)
          try {
            env.liveIndex.refreshCurrentKtFile(caller)
            verify(kotlinUsed, hasTargetUsage = true)
            changeDocument(caller, kotlinUsed, kotlinDisk, version = 2, revision = 4033L)
            env.liveIndex.applyDocumentEdit(caller, null)
            verify(kotlinDisk, hasTargetUsage = false)
          } finally {
            closeDocument(caller)
          }
          assertEquals(javaText, Files.readAllBytes(target).decodeToString())
          assertEquals(kotlinDisk, Files.readAllBytes(caller).decodeToString())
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

  @Test
  fun findsKotlinOperatorsThatCallAnOverrideOfTheExactJavaBaseMethod() = withWorkspace {
    val name = "AcsReturnOperatorOverrideTarget"
    val pkg = "com.tom.rv2ide.testing.kotlinfixture.app"
    val dir = "app/src/main/java/${pkg.replace('.', '/')}"
    val target = fixturePath("$dir/$name.java")
    val caller = fixturePath("$dir/${name}Client.kt")
    val previous = listOf(target, caller).associateWith { if (Files.exists(it)) Files.readAllBytes(it) else null }
    val javaText = """
        package $pkg;
        public class $name {
          public int minus(int value) { return value; }
          public int minus(boolean value) { return value ? 1 : 0; }
          int minus(char value) { return value; }
          void discard() {
            minus(1);
            minus('x');
          }
        }
    """.trimIndent()
    val kotlinDisk = """
        package $pkg
        open class AcsOperatorOverrideMiddle : $name() {
          override operator fun minus(value: Int): Int = value
        }
        class AcsOperatorOverrideLeaf : AcsOperatorOverrideMiddle() {
          override operator fun minus(value: Int): Int = value + 1
          override operator fun minus(value: Boolean): Int = if (value) 1 else 0
          override operator fun minus(value: Char): Int = value.code
          operator fun minusAssign(value: Int) = Unit
        }
        open class AcsOperatorPeerBase {
          open operator fun minus(value: Int): Int = value
        }
        class AcsOperatorPeer : AcsOperatorPeerBase() {
          override operator fun minus(value: Int): Int = value + 2
        }
        fun operatorControls(leaf: AcsOperatorOverrideLeaf, peer: AcsOperatorPeer): Int {
          leaf -= 9
          return (leaf - true) + (peer - 2)
        }
    """.trimIndent() + "\n"
    val kotlinUsed = kotlinDisk +
        "fun operatorResult(leaf: AcsOperatorOverrideLeaf): Int = leaf - 1\n" +
        "fun packageOperatorResult(leaf: AcsOperatorOverrideLeaf): Int = leaf - 'x'\n"
    try {
      Files.write(target, javaText.toByteArray())
      Files.write(caller, kotlinDisk.toByteArray())
      openDocument(target, javaText, version = 1, revision = 4041L)
      prepareAnalysisPaths()
      runAnalysis {
        val env = LiveAnalysisEnvironment(KotlinProjectClasspathProvider(workspace), analysisApiJar())
        try {
          val started = env.start()
          assertTrue(env.startFailure?.stackTraceToString(), started)
          val inspection = UnusedReturnValue().sharedLocalInspectionTool as UnusedReturnValueLocalInspection
          fun verify(text: String, hasTargetUsage: Boolean) = readSearch(env) {
            val javaFile = requireNotNull(env.javaFiles.currentFile(target, 1, 4041L))
            val methods = javaFile.classes.single().findMethodsByName("minus", false)
            val exact = methods.single { it.parameterList.parameters.single().type.canonicalText == "int" }
            val overload = methods.single { it.parameterList.parameters.single().type.canonicalText == "boolean" }
            val packageMethod = methods.single { it.parameterList.parameters.single().type.canonicalText == "char" }
            val candidates = listOf(exact, overload, packageMethod)
            val ktFile = requireNotNull(env.liveIndex.getCurrentKtFile(caller))
            val fileScope = GlobalSearchScope.fileScope(ktFile)
            fun verifyOperator(anchor: String, owner: String, function: String, expected: PsiMethod?): Int {
              val offset = text.indexOf(anchor)
              val forward = requireNotNull(ktFile.findReferenceAt(offset)) { "No operator reference at $anchor" }
              val operation = forward.element.parent as KtBinaryExpression
              assertSame(operation.operationReference, forward.element)
              val declaration = forward.resolve() as KtNamedFunction
              assertSame(ktFile, declaration.containingFile)
              assertEquals(owner, PsiTreeUtil.getParentOfType(declaration, KtClass::class.java)?.name)
              assertEquals(function, declaration.name)
              for (candidate in candidates) {
                assertFalse("$anchor directly references the Kotlin function", forward.isReferenceTo(candidate))
                val hits = MethodReferencesSearch.search(candidate, LocalSearchScope(operation), true).findAll()
                assertEquals("Local operator search at $anchor for $candidate", if (candidate === expected) 1 else 0, hits.size)
                for (hit in hits) {
                  assertSame(forward.element, hit.element)
                  assertEquals(forward.rangeInElement, hit.rangeInElement)
                  assertSame(declaration, hit.resolve())
                }
              }
              return offset
            }
            fun offsets(method: PsiMethod): List<Int> =
                MethodReferencesSearch.search(method, fileScope, true).findAll().map { ref ->
                  assertSame("Reference escaped $fileScope", ktFile, ref.element.containingFile)
                  ref.element.textRange.startOffset + ref.rangeInElement.startOffset
                }.sorted()
            val other = verifyOperator("- true", "AcsOperatorOverrideLeaf", "minus", overload)
            verifyOperator("- 2", "AcsOperatorPeer", "minus", null)
            verifyOperator("-= 9", "AcsOperatorOverrideLeaf", "minusAssign", null)
            val expected = if (hasTargetUsage) listOf(verifyOperator("- 1", "AcsOperatorOverrideLeaf", "minus", exact)) else emptyList()
            val expectedPackage = if (hasTargetUsage) {
              listOf(verifyOperator("- 'x'", "AcsOperatorOverrideLeaf", "minus", packageMethod))
            } else emptyList()
            assertEquals(expected, offsets(exact))
            assertEquals(listOf(other), offsets(overload))
            assertEquals(expectedPackage, offsets(packageMethod))

            val manager = InspectionManager.getInstance(env.project)
            fun verifyOfficial(method: PsiMethod, javaAnchor: String, expectedOffsets: List<Int>, expectComplete: Boolean) {
              val usages = mutableSetOf<Pair<PsiFile, Int>>()
              val complete = UnusedSymbolUtil.processUsages(env.project, javaFile, method, null) { usage ->
                usages.add(requireNotNull(usage.file) to usage.navigationOffset)
                true
              }
              assertEquals("Official usage search completion for $method", expectComplete, complete)
              val problems = inspection.checkMethod(method, manager, true)
              if (!expectComplete) {
                assertTrue("Cost guard stops before enumerating references", usages.isEmpty())
                assertNull("A search stopped by the cost guard must not report", problems)
              } else {
                assertEquals("Official usage locations for $method",
                    setOf(javaFile to javaText.indexOf(javaAnchor)) + expectedOffsets.map { ktFile to it }, usages)
                if (hasTargetUsage) assertNull("The operator consumes the result of $method", problems)
                else assertSame(method.nameIdentifier, requireNotNull(problems).single().psiElement)
              }
            }
            val useScope = UnusedSymbolUtil.getUseScope(exact) as GlobalSearchScope
            val cost = PsiSearchHelper.getInstance(env.project).isCheapEnoughToSearch(exact.name, useScope, null)
            assertFalse("The public method has a Java call", cost == PsiSearchHelper.SearchCostResult.ZERO_OCCURRENCES)
            verifyOfficial(exact, "minus(1)", expected, expectComplete = cost == PsiSearchHelper.SearchCostResult.FEW_OCCURRENCES)
            verifyOfficial(packageMethod, "minus('x')", expectedPackage, expectComplete = true)
          }
          verify(kotlinDisk, hasTargetUsage = false)
          openDocument(caller, kotlinUsed, version = 1, revision = 4042L)
          try {
            env.liveIndex.refreshCurrentKtFile(caller)
            verify(kotlinUsed, hasTargetUsage = true)
            changeDocument(caller, kotlinUsed, kotlinDisk, version = 2, revision = 4043L)
            env.liveIndex.applyDocumentEdit(caller, null)
            verify(kotlinDisk, hasTargetUsage = false)
          } finally {
            closeDocument(caller)
          }
          assertEquals(javaText, Files.readAllBytes(target).decodeToString())
          assertEquals(kotlinDisk, Files.readAllBytes(caller).decodeToString())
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

  @Test
  fun findsKotlinContainsInExpressionsAndWhenWithoutCountingForLoop() = checkAcrossFiles(
      targetName = "AcsReturnContainsTarget",
      members = "boolean contains(int n) { return n > 0; } boolean contains(boolean b) { return b; }" +
          " public java.util.Iterator<Integer> iterator() { return java.util.Collections.singletonList(0).iterator(); }" +
          " public static final class Peer { boolean contains(int n) { return n > 0; } }",
      parameterTypes = listOf("int"),
      javaAccess = "contains(1)",
      kotlinUse = "run { for (x in target) { }; val member = 1 in (target); val nonMember = 2 !in (target); " +
          "val condition = when (3) { in /*range*/ target -> 1; !in /*negated*/ target -> 2; else -> 0 }; " +
          "if (7 !in AcsReturnContainsTarget.Peer() && member && nonMember) condition else 0 }",
      kotlinAnchor = "in /*range*/",
      kotlinControl = "run { for (x in target) { }; if (true !in target || 7 !in AcsReturnContainsTarget.Peer()) 1 else 0 /* 1 in (target) */ }",
      kotlinAdditionalAnchors = listOf("in (target)", "!in (target)", "!in /*negated*/"),
      localControl = OperatorControl("!in AcsReturnContainsTarget.Peer()", "contains", "Peer"),
      javaResultSuffix = " ? 1 : 0",
      packageScoped = true,
  )

  @Test
  fun findsNestedKotlinImplicitInvokeForTheExactJavaOverload() = checkAcrossFiles(
      targetName = "AcsReturnInvokeTarget",
      members = "int invoke(int n) { return n; } int invoke(boolean b) { return b ? 1 : 0; }" +
          " AcsReturnInvokeTarget invoke() { return this; }" +
          " public static final class Peer { int invoke(int n) { return n; } }",
      parameterTypes = listOf("int"),
      javaAccess = "invoke(1)",
      kotlinUse = "run { fun ordinary(n: Int) = n; val peer = AcsReturnInvokeTarget.Peer(); ordinary(0) + peer(2) + target()(1) }",
      kotlinAnchor = "(1)",
      kotlinControl = "run { fun ordinary(n: Int) = n; val peer = AcsReturnInvokeTarget.Peer(); " +
          "ordinary(3) + peer(2) + target()(false) + target.invoke(false) /* target()(1) */ }",
      kotlinUsageAnchor = "target()(1)",
      localControl = OperatorControl("(2)", "invoke", "Peer", usageAnchor = "peer(2)"),
      packageScoped = true,
  )

  @Test
  fun findsKotlinImplicitInvokeWithATrailingLambdaOnly() = checkAcrossFiles(
      targetName = "AcsReturnLambdaInvokeTarget",
      members = "int invoke(Runnable task) { return 1; } int invoke(boolean b) { return b ? 1 : 0; }" +
          " public static final class Peer { int invoke(Runnable task) { return 2; } }",
      parameterTypes = listOf("java.lang.Runnable"),
      javaAccess = "invoke(() -> {})",
      kotlinUse = "run { val peer = AcsReturnLambdaInvokeTarget.Peer(); val other = peer { }; other + (target { val payload = 1 }) }",
      kotlinAnchor = "{ val payload = 1 }",
      kotlinControl = "run { val peer = AcsReturnLambdaInvokeTarget.Peer(); val other = peer { }; other + target(false) /* target { val payload = 1 } */ }",
      kotlinUsageAnchor = "target { val payload = 1 }",
      localControl = OperatorControl("{ }", "invoke", "Peer", usageAnchor = "peer { }"),
      packageScoped = true,
  )

  @Test
  fun findsKotlinImplicitInvokeOnOverridesOfTheExactJavaBaseMethod() = withWorkspace {
    val name = "AcsReturnInvokeOverrideTarget"
    val pkg = "com.tom.rv2ide.testing.kotlinfixture.app"
    val dir = "app/src/main/java/${pkg.replace('.', '/')}"
    val target = fixturePath("$dir/$name.java")
    val caller = fixturePath("$dir/${name}Client.kt")
    val previous = listOf(target, caller).associateWith { if (Files.exists(it)) Files.readAllBytes(it) else null }
    val javaAccess = "invoke(new int[]{1, 2})"
    val javaText = """
        package $pkg;
        public class $name {
          int invoke(int[] values) { return values.length; }
          int invoke(Runnable task) { return 1; }
          void discard() { $javaAccess; }
        }
    """.trimIndent()
    val kotlinDisk = """
        package $pkg
        open class AcsInvokeOverrideMiddle : $name() {
          override operator fun invoke(vararg values: Int): Int = values.size
        }
        class AcsInvokeOverrideLeaf : AcsInvokeOverrideMiddle() {
          override operator fun invoke(vararg values: Int): Int = values.size + 1
          override operator fun invoke(task: Runnable): Int = 1
        }
        open class AcsInvokeOverridePeerBase {
          open operator fun invoke(vararg values: Int): Int = values.size
        }
        class AcsInvokeOverridePeer : AcsInvokeOverridePeerBase() {
          override operator fun invoke(vararg values: Int): Int = values.size + 2
        }
        fun leafForInvoke(leaf: AcsInvokeOverrideLeaf): AcsInvokeOverrideLeaf = leaf
        fun invokeControls(leaf: AcsInvokeOverrideLeaf, peer: AcsInvokeOverridePeer, function: (Int) -> Int): Int {
          fun ordinary(value: Int): Int = value
          return leaf { } + peer(2, 3) + ordinary(3) + function(4)
        }
    """.trimIndent() + "\n"
    val kotlinUsed = kotlinDisk + "fun invokeResult(leaf: AcsInvokeOverrideLeaf): Int = leafForInvoke(leaf)(1, 2)\n"
    try {
      Files.write(target, javaText.toByteArray())
      Files.write(caller, kotlinDisk.toByteArray())
      openDocument(target, javaText, version = 1, revision = 4051L)
      prepareAnalysisPaths()
      runAnalysis {
        val env = LiveAnalysisEnvironment(KotlinProjectClasspathProvider(workspace), analysisApiJar())
        try {
          val started = env.start()
          assertTrue(env.startFailure?.stackTraceToString(), started)
          val inspection = UnusedReturnValue().sharedLocalInspectionTool as UnusedReturnValueLocalInspection
          fun verify(text: String, hasTargetUsage: Boolean) = readSearch(env) {
            val javaFile = requireNotNull(env.javaFiles.currentFile(target, 1, 4051L))
            val methods = javaFile.classes.single().findMethodsByName("invoke", false)
            val exact = methods.single { it.parameterList.parameters.single().type.canonicalText == "int[]" }
            val overload = methods.single { it.parameterList.parameters.single().type.canonicalText == "java.lang.Runnable" }
            assertFalse("The Java array parameter is not varargs", exact.isVarArgs)
            assertTrue(exact.hasModifierProperty(PsiModifier.PACKAGE_LOCAL))
            val ktFile = requireNotNull(env.liveIndex.getCurrentKtFile(caller))
            val fileScope = GlobalSearchScope.fileScope(ktFile)
            fun verifyCall(expression: String, argumentAnchor: String, owner: String?, expected: PsiMethod?): Int {
              val start = text.indexOf(expression)
              assertTrue("Missing $expression", start >= 0)
              val leaf = requireNotNull(ktFile.findElementAt(start + expression.indexOf(argumentAnchor)))
              val call = requireNotNull(PsiTreeUtil.getParentOfType(leaf, KtCallExpression::class.java, true))
              assertEquals(expression, call.text)
              val forward = call.references.single { it is KtInvokeFunctionReference } as KtInvokeFunctionReference
              val resolved = forward.resolve()
              if (owner == null) {
                assertNull("$expression is not a custom implicit invoke", resolved)
              } else {
                val declaration = resolved as KtNamedFunction
                assertSame(ktFile, declaration.containingFile)
                assertEquals(owner, PsiTreeUtil.getParentOfType(declaration, KtClass::class.java)?.name)
                assertEquals("invoke", declaration.name)
              }
              for (method in methods) {
                assertFalse("$expression must not directly reference $method", forward.isReferenceTo(method))
                val hits = MethodReferencesSearch.search(method, LocalSearchScope(call), true).findAll()
                assertEquals("Local invoke search at $expression for $method", if (method === expected) 1 else 0, hits.size)
                for (hit in hits) {
                  assertSame(call, hit.element)
                  assertEquals(forward.rangeInElement, hit.rangeInElement)
                  assertEquals(forward.ranges, (hit as KtInvokeFunctionReference).ranges)
                  assertSame(resolved, hit.resolve())
                }
              }
              return start
            }
            fun offsets(method: PsiMethod): List<Int> =
                MethodReferencesSearch.search(method, fileScope, true).findAll().map { ref ->
                  assertSame("Reference escaped $fileScope", ktFile, ref.element.containingFile)
                  assertTrue("Expected an implicit invoke reference", ref is KtInvokeFunctionReference)
                  ref.element.textRange.startOffset + ref.rangeInElement.startOffset
                }.sorted()
            val other = verifyCall("leaf { }", "{", "AcsInvokeOverrideLeaf", overload)
            verifyCall("peer(2, 3)", "(", "AcsInvokeOverridePeer", null)
            verifyCall("ordinary(3)", "(", null, null)
            verifyCall("function(4)", "(", null, null)
            val expected = if (hasTargetUsage) {
              listOf(verifyCall("leafForInvoke(leaf)(1, 2)", "(1, 2)", "AcsInvokeOverrideLeaf", exact))
            } else emptyList()
            assertEquals(expected, offsets(exact))
            assertEquals(listOf(other), offsets(overload))

            val usages = mutableSetOf<Pair<PsiFile, Int>>()
            assertTrue("Official usage search must complete", UnusedSymbolUtil.processUsages(env.project, javaFile, exact, null) { usage ->
              usages.add(requireNotNull(usage.file) to usage.navigationOffset)
              true
            })
            assertEquals(setOf(javaFile to javaText.indexOf(javaAccess)) + expected.map { ktFile to it }, usages)
            val problems = inspection.checkMethod(exact, InspectionManager.getInstance(env.project), true)
            if (hasTargetUsage) assertNull("The implicit invocation consumes the result", problems)
            else assertSame(exact.nameIdentifier, requireNotNull(problems).single().psiElement)
          }
          verify(kotlinDisk, hasTargetUsage = false)
          openDocument(caller, kotlinUsed, version = 1, revision = 4052L)
          try {
            env.liveIndex.refreshCurrentKtFile(caller)
            verify(kotlinUsed, hasTargetUsage = true)
            changeDocument(caller, kotlinUsed, kotlinDisk, version = 2, revision = 4053L)
            env.liveIndex.applyDocumentEdit(caller, null)
            verify(kotlinDisk, hasTargetUsage = false)
          } finally {
            closeDocument(caller)
          }
          assertEquals(javaText, Files.readAllBytes(target).decodeToString())
          assertEquals(kotlinDisk, Files.readAllBytes(caller).decodeToString())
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

  @Test
  fun findsKotlinLoopIteratorWithoutCountingOtherReceiversOrContains() = checkAcrossFiles(
      targetName = "AcsReturnIteratorTarget",
      members = "java.util.Iterator<Integer> iterator() { return java.util.Collections.singletonList(1).iterator(); }" +
          " java.util.Iterator<Integer> iterator(int n) { return java.util.Collections.singletonList(n).iterator(); }" +
          " boolean contains(int n) { return n > 0; }" +
          " public static final class Peer {" +
          " java.util.Iterator<Integer> iterator() { return java.util.Collections.singletonList(2).iterator(); } }",
      parameterTypes = emptyList(),
      javaAccess = "iterator()",
      kotlinUse = "run { var total = 0; for (item in AcsReturnIteratorTarget.Peer()) { total += item }; " +
          "for (item in target) { total += item }; if (1 in target) total else 0 }",
      kotlinAnchor = "in target)",
      kotlinControl = "run { var total = 0; for (item in AcsReturnIteratorTarget.Peer()) { total += item }; " +
          "target.iterator(2); if (1 in target) total else 0 /* for (item in target) */ }",
      localControl = OperatorControl("in AcsReturnIteratorTarget.Peer()", "iterator", "Peer"),
      javaResultSuffix = ".hashCode()",
      packageScoped = true,
  )

  @Test
  fun findsKotlinLoopStepsOnTheIteratorRatherThanTheRange() = checkAcrossFiles(
      targetName = "AcsReturnLoopStepTarget",
      members = "private int remaining = 1; boolean hasNext() { return remaining > 0; } int next() { return remaining--; }" +
          " int next(int fallback) { return fallback; }" +
          " public static final class Range {" +
          " private final AcsReturnLoopStepTarget cursor;" +
          " public Range(AcsReturnLoopStepTarget cursor) { this.cursor = cursor; }" +
          " AcsReturnLoopStepTarget iterator() { return cursor; }" +
          " boolean hasNext() { return false; } int next() { return 9; } }" +
          " public static final class Peer { Peer iterator() { return this; }" +
          " boolean hasNext() { return false; } int next() { return 0; } }",
      parameterTypes = emptyList(),
      javaAccess = "next()",
      kotlinUse = "run { var total = 0; for (item in AcsReturnLoopStepTarget.Peer()) { total += item }; " +
          "for (item in AcsReturnLoopStepTarget.Range(target)) { total += item }; total }",
      kotlinAnchor = "in AcsReturnLoopStepTarget.Range(target)",
      kotlinControl = "run { var total = 0; for (item in AcsReturnLoopStepTarget.Peer()) { total += item }; " +
          "total + target.next(4) /* for (item in AcsReturnLoopStepTarget.Range(target)) */ }",
      localControl = OperatorControl("in AcsReturnLoopStepTarget.Peer()", "next", "Peer"),
      packageScoped = true,
      verifyKotlin = ::verifyLoopProtocolTargets,
  )

  private fun verifyLoopProtocolTargets(next: PsiMethod, caller: KtFile, text: String, hasTargetLoop: Boolean) {
    val cursor = requireNotNull(next.containingClass)
    val range = requireNotNull(cursor.findInnerClassByName("Range", false))
    val iterator = range.findMethodsByName("iterator", false).single()
    val hasNext = cursor.findMethodsByName("hasNext", false).single()
    val rangeHasNext = range.findMethodsByName("hasNext", false).single()
    val rangeNext = range.findMethodsByName("next", false).single()
    fun offsets(candidate: PsiMethod, scope: SearchScope): List<Int> =
        MethodReferencesSearch.search(candidate, scope, true).findAll().map { ref ->
          assertSame(caller, ref.element.containingFile)
          assertTrue("${candidate.name} should be a loop reference", ref is KtForLoopInReference)
          assertTrue("Loop reference must resolve to ${candidate.name}", ref.isReferenceTo(candidate))
          ref.element.textRange.startOffset + ref.rangeInElement.startOffset
        }
    val expected = if (hasTargetLoop) {
      val offset = text.indexOf("in AcsReturnLoopStepTarget.Range(target)")
      val reference = requireNotNull(caller.findReferenceAt(offset)) as KtForLoopInReference
      assertTrue("Range.iterator must be the actual iterator factory", reference.isReferenceTo(iterator))
      assertTrue("Loop condition must call the cursor", reference.isReferenceTo(hasNext))
      assertTrue("Loop element must come from the cursor", reference.isReferenceTo(next))
      assertFalse("Loop must not use the range condition", reference.isReferenceTo(rangeHasNext))
      assertFalse("Loop must not fetch elements from the range", reference.isReferenceTo(rangeNext))
      listOf(offset).also {
        assertEquals("Cursor condition in loop scope", it, offsets(hasNext, LocalSearchScope(reference.element)))
      }
    } else emptyList()
    val fileScope = GlobalSearchScope.fileScope(caller)
    assertEquals("Cursor condition in caller file", expected, offsets(hasNext, fileScope))
    assertTrue("Range condition must have no loop use", offsets(rangeHasNext, fileScope).isEmpty())
    assertTrue("Range next must have no loop use", offsets(rangeNext, fileScope).isEmpty())
  }

  @Test
  fun findsKotlinDestructuringComponentsByPositionWithoutCountingIgnoredEntries() = checkAcrossFiles(
      targetName = "AcsReturnComponentTarget",
      members = "int component1() { return 1; } int component2() { return 2; }" +
          " int component2(int fallback) { return fallback; }" +
          " public static final class Peer { int component1() { return 3; } int component2() { return 4; } }",
      parameterTypes = emptyList(),
      javaAccess = "component2()",
      kotlinUse = "run { val (peerFirst, peerSecond) = AcsReturnComponentTarget.Peer(); " +
          "val (keptFirst, _) = target; val (_, selectedSecond) = target; " +
          "var total = peerFirst + peerSecond + keptFirst + selectedSecond; " +
          "for ((_, loopSecond) in listOf(target)) { total += loopSecond }; total }",
      kotlinAnchor = "selectedSecond)",
      kotlinAdditionalAnchors = listOf("loopSecond)"),
      kotlinControl = "run { val (peerFirst, peerSecond) = AcsReturnComponentTarget.Peer(); " +
          "val (keptFirst, _) = target; peerFirst + peerSecond + keptFirst + target.component2(4) }",
      localControl = OperatorControl("peerSecond)", "component2", "Peer"),
      packageScoped = true,
      verifyKotlin = { method, caller, text, _ -> verifyDestructuringPositions(method, caller, text) },
  )

  private fun verifyDestructuringPositions(second: PsiMethod, caller: KtFile, text: String) {
    val first = requireNotNull(second.containingClass).findMethodsByName("component1", false).single()
    fun offsets(method: PsiMethod, scope: SearchScope): List<Int> =
        MethodReferencesSearch.search(method, scope, true).findAll().map { ref ->
          assertSame(caller, ref.element.containingFile)
          assertTrue("Expected a destructuring reference", ref is KtDestructuringDeclarationReference)
          assertTrue("Entry must resolve to ${method.name}", ref.isReferenceTo(method))
          ref.element.textRange.startOffset + ref.rangeInElement.startOffset
        }
    val offset = text.indexOf("keptFirst,")
    val reference = requireNotNull(caller.findReferenceAt(offset)) as KtDestructuringDeclarationReference
    assertTrue("First position must resolve to component1", reference.isReferenceTo(first))
    assertFalse("First position must not resolve to component2", reference.isReferenceTo(second))
    assertEquals("Only the non-ignored first position counts", listOf(offset), offsets(first, GlobalSearchScope.fileScope(caller)))
    val declarationScope = LocalSearchScope(reference.element.parent)
    assertEquals("First position inside the declaration", listOf(offset), offsets(first, declarationScope))
    assertTrue("Ignored second position must not count", offsets(second, declarationScope).isEmpty())
  }

  @Test
  fun findsKotlinDelegatedAccessorsOnTheProvidedDelegate() = checkAcrossFiles(
      targetName = "AcsReturnDelegateTarget",
      members = """
          private int value = 1;
          int getValue(Object owner, kotlin.reflect.KProperty<?> property) { return value; }
          int getValue(Object owner, kotlin.reflect.KProperty<?> property, int fallback) { return fallback; }
          void setValue(Object owner, kotlin.reflect.KProperty<?> property, int next) { value = next; }
          public static final class Factory {
            private final AcsReturnDelegateTarget stored;
            public Factory(AcsReturnDelegateTarget stored) { this.stored = stored; }
            AcsReturnDelegateTarget provideDelegate(Object owner, kotlin.reflect.KProperty<?> property) { return stored; }
            int getValue(Object owner, kotlin.reflect.KProperty<?> property) { return -1; }
            void setValue(Object owner, kotlin.reflect.KProperty<?> property, int next) {}
          }
          public static final class Peer {
            int getValue(Object owner, kotlin.reflect.KProperty<?> property) { return 2; }
          }
      """.trimIndent(),
      parameterTypes = listOf("java.lang.Object", "kotlin.reflect.KProperty<?>"),
      javaAccess = "getValue(null, null)",
      kotlinUse = "run { val peerValue by AcsReturnDelegateTarget.Peer(); val directValue by target; " +
          "var providedValue by AcsReturnDelegateTarget.Factory(target); providedValue = 7; peerValue + directValue + providedValue }",
      kotlinAnchor = "by target",
      kotlinAdditionalAnchors = listOf("by AcsReturnDelegateTarget.Factory(target)"),
      kotlinControl = "run { val peerValue by AcsReturnDelegateTarget.Peer(); peerValue + target.getValue(null, null, 3) }",
      localControl = OperatorControl("by AcsReturnDelegateTarget.Peer()", "getValue", "Peer"),
      packageScoped = true,
      verifyKotlin = ::verifyPropertyDelegationTargets,
  )

  private fun verifyPropertyDelegationTargets(getter: PsiMethod, caller: KtFile, text: String, hasTarget: Boolean) {
    val owner = requireNotNull(getter.containingClass)
    val setter = owner.findMethodsByName("setValue", false).single()
    val factory = requireNotNull(owner.findInnerClassByName("Factory", false))
    val provider = factory.findMethodsByName("provideDelegate", false).single()
    val factoryGetter = factory.findMethodsByName("getValue", false).single()
    val factorySetter = factory.findMethodsByName("setValue", false).single()
    fun offsets(candidate: PsiMethod, scope: SearchScope): List<Int> =
        MethodReferencesSearch.search(candidate, scope, true).findAll().map { ref ->
          assertSame(caller, ref.element.containingFile)
          assertTrue("Expected a property delegation reference", ref is KtPropertyDelegationMethodsReference)
          assertTrue("Delegation must target ${candidate.name}", ref.isReferenceTo(candidate))
          ref.element.textRange.startOffset + ref.rangeInElement.startOffset
        }
    val expected = if (hasTarget) {
      val direct = requireNotNull(caller.findReferenceAt(text.indexOf("by target"))) as KtPropertyDelegationMethodsReference
      assertFalse("A val delegate must not call setValue", direct.isReferenceTo(setter))
      assertFalse("Direct delegation must not use the factory", direct.isReferenceTo(provider))
      val offset = text.indexOf("by AcsReturnDelegateTarget.Factory(target)")
      val provided = requireNotNull(caller.findReferenceAt(offset)) as KtPropertyDelegationMethodsReference
      assertTrue("The factory must provide the delegate", provided.isReferenceTo(provider))
      assertTrue("The delegate returned by the factory handles writes", provided.isReferenceTo(setter))
      val scope = LocalSearchScope(provided.element.parent)
      assertEquals("Provider within the delegated property", listOf(offset), offsets(provider, scope))
      assertEquals("Setter within the delegated property", listOf(offset), offsets(setter, scope))
      listOf(offset)
    } else emptyList()
    val fileScope = GlobalSearchScope.fileScope(caller)
    assertEquals("Only mutable delegation uses the actual setter", expected, offsets(setter, fileScope))
    assertEquals("Only the factory call provides a delegate", expected, offsets(provider, fileScope))
    assertTrue("The factory's own getter is not used", offsets(factoryGetter, fileScope).isEmpty())
    assertTrue("The factory's own setter is not used", offsets(factorySetter, fileScope).isEmpty())
  }

  @Test
  fun findsIndexedWriteBackButNotInPlacePlusAssign() = checkAcrossFiles(
      targetName = "AcsReturnCompoundIndexTarget",
      members = "int get(int i) { return i; } void set(int i, int value) {}" +
          " Cell get(boolean b) { return new Cell(); } void set(boolean b, Cell value) {}" +
          " public static final class Cell { void plusAssign(int delta) {} }",
      parameterTypes = listOf("int"),
      javaAccess = "get(1)",
      kotlinUse = "run { target[true] += 2; target[1] += 1; 0 }",
      kotlinAnchor = "[1]",
      kotlinControl = "run { target[true] += 3; 0 /* target[1] += 1 */ }",
      kotlinUsageAnchor = "target[1]",
      packageScoped = true,
      verifyKotlin = ::verifyIndexedWriteBack,
  )

  private fun verifyIndexedWriteBack(method: PsiMethod, caller: KtFile, text: String, hasWriteBack: Boolean) {
    val owner = requireNotNull(method.containingClass)
    val setters = owner.findMethodsByName("set", false)
    val setter = setters.single { it.parameterList.parameters[0].type.canonicalText == "int" }
    val otherSetter = setters.single { it.parameterList.parameters[0].type.canonicalText == "boolean" }
    val mutator = requireNotNull(owner.findInnerClassByName("Cell", false)).findMethodsByName("plusAssign", false).single()
    fun accessAt(anchor: String): KtArrayAccessExpression {
      val offset = text.indexOf(anchor) + anchor.indexOf('[')
      return requireNotNull(caller.findReferenceAt(offset)).element as KtArrayAccessExpression
    }
    fun offsets(candidate: PsiMethod, scope: SearchScope): List<Int> =
        MethodReferencesSearch.search(candidate, scope, true).findAll().map { ref ->
          assertSame(caller, ref.element.containingFile)
          assertTrue("Search result must resolve to ${candidate.name}", ref.isReferenceTo(candidate))
          ref.element.textRange.startOffset + ref.rangeInElement.startOffset
        }
    val inPlace = accessAt("target[true]")
    val inPlaceExpression = inPlace.parent as KtBinaryExpression
    analyze(inPlaceExpression) {
      val call = requireNotNull(inPlaceExpression.resolveToCall()?.successfulCallOrNull<KaFunctionCall<*>>())
      assertTrue(mutator.manager.areElementsEquivalent(mutator, call.partiallyAppliedSymbol.signature.symbol.psi))
    }
    assertTrue("In-place assignment must not call its available setter", offsets(otherSetter, GlobalSearchScope.fileScope(caller)).isEmpty())
    assertTrue("In-place assignment must not call the int setter", offsets(setter, LocalSearchScope(inPlace)).isEmpty())
    val expected = if (hasWriteBack) {
      val access = accessAt("target[1]")
      val expression = access.parent as KtBinaryExpression
      analyze(expression) {
        val call = requireNotNull(expression.resolveToCall()?.successfulCallOrNull<KaCompoundArrayAccessCall>())
        assertTrue(method.manager.areElementsEquivalent(method, call.getterCall.partiallyAppliedSymbol.signature.symbol.psi))
        assertTrue(setter.manager.areElementsEquivalent(setter, call.setterCall.partiallyAppliedSymbol.signature.symbol.psi))
      }
      listOf(text.indexOf("target[1]")).also {
        assertEquals("Write-back in expression scope", it, offsets(setter, LocalSearchScope(access)))
      }
    } else emptyList()
    assertEquals("Only actual write-back should be returned", expected, offsets(setter, GlobalSearchScope.fileScope(caller)))
  }

  @Test
  fun findsConsumedKotlinIndexedReadsOnOverridesOfTheExactJavaGetter() = withWorkspace {
    val name = "AcsReturnIndexedOverrideTarget"
    val pkg = "com.tom.rv2ide.testing.kotlinfixture.app"
    val dir = "app/src/main/java/${pkg.replace('.', '/')}"
    val target = fixturePath("$dir/$name.java")
    val caller = fixturePath("$dir/${name}Client.kt")
    val previous = listOf(target, caller).associateWith { if (Files.exists(it)) Files.readAllBytes(it) else null }
    val javaText = """
        package $pkg;
        public class $name {
          int get(int index) { return index; }
          int get(boolean index) { return index ? 1 : 0; }
          void set(int index, int value) {}
          void discard() { get(1); }
        }
    """.trimIndent()
    val kotlinDisk = """
        package $pkg
        open class AcsIndexedOverrideMiddle : $name() {
          override operator fun get(index: Int): Int = index
        }
        class AcsIndexedOverrideLeaf : AcsIndexedOverrideMiddle() {
          override operator fun get(index: Int): Int = index + 1
          override operator fun get(index: Boolean): Int = if (index) 1 else 0
        }
        fun indexedOverrideControls(leaf: AcsIndexedOverrideLeaf): Int {
          leaf[2] = 8
          return leaf[true]
        }
    """.trimIndent() + "\n"
    val kotlinUsed = kotlinDisk + "fun indexedOverrideResult(leaf: AcsIndexedOverrideLeaf): Int { leaf[1] += 1; return leaf[3] }\n"
    try {
      Files.write(target, javaText.toByteArray())
      Files.write(caller, kotlinDisk.toByteArray())
      openDocument(target, javaText, version = 1, revision = 4061L)
      prepareAnalysisPaths()
      runAnalysis {
        val env = LiveAnalysisEnvironment(KotlinProjectClasspathProvider(workspace), analysisApiJar())
        try {
          val started = env.start()
          assertTrue(env.startFailure?.stackTraceToString(), started)
          val inspection = UnusedReturnValue().sharedLocalInspectionTool as UnusedReturnValueLocalInspection
          fun verify(text: String, hasTargetUsage: Boolean) = readSearch(env) {
            val javaFile = requireNotNull(env.javaFiles.currentFile(target, 1, 4061L))
            val owner = javaFile.classes.single()
            val getters = owner.findMethodsByName("get", false)
            val getter = getters.single { it.parameterList.parameters.single().type.canonicalText == "int" }
            val overload = getters.single { it.parameterList.parameters.single().type.canonicalText == "boolean" }
            val setter = owner.findMethodsByName("set", false).single()
            val ktFile = requireNotNull(env.liveIndex.getCurrentKtFile(caller))
            fun referenceAt(anchor: String): KtArrayAccessReference {
              val offset = text.indexOf(anchor)
              assertTrue("Missing $anchor", offset >= 0)
              return requireNotNull(ktFile.findReferenceAt(offset + anchor.indexOf('['))) as KtArrayAccessReference
            }
            fun verifyRead(anchor: String, expected: PsiMethod): Int {
              val forward = referenceAt(anchor)
              val declaration = forward.resolve() as KtNamedFunction
              assertSame(ktFile, declaration.containingFile)
              assertEquals("AcsIndexedOverrideLeaf", PsiTreeUtil.getParentOfType(declaration, KtClass::class.java)?.name)
              assertEquals("get", declaration.name)
              for (method in getters) {
                assertFalse("$anchor resolves to the override, not $method", forward.isReferenceTo(method))
                val hits = MethodReferencesSearch.search(method, LocalSearchScope(forward.element), true).findAll()
                assertEquals("Local read search at $anchor for $method", if (method === expected) 1 else 0, hits.size)
                for (hit in hits) {
                  assertSame(forward.element, hit.element)
                  assertEquals(forward.rangeInElement, hit.rangeInElement)
                  assertEquals(forward.ranges, (hit as KtArrayAccessReference).ranges)
                  assertSame(declaration, hit.resolve())
                }
              }
              return text.indexOf(anchor)
            }
            verifyRead("leaf[true]", overload)
            val write = referenceAt("leaf[2]")
            assertTrue("The control uses the Java setter", write.isReferenceTo(setter))
            assertTrue("A write does not use the getter",
                MethodReferencesSearch.search(getter, LocalSearchScope(write.element), true).findAll().isEmpty())
            val expectedGet = if (hasTargetUsage) listOf(verifyRead("leaf[1]", getter), verifyRead("leaf[3]", getter)) else emptyList()

            val usages = mutableSetOf<Pair<PsiFile, Int>>()
            assertTrue("Official usage search must complete", UnusedSymbolUtil.processUsages(env.project, javaFile, getter, null) { usage ->
              usages.add(requireNotNull(usage.file) to usage.navigationOffset)
              true
            })
            assertEquals(setOf(javaFile to javaText.indexOf("get(1)")) + expectedGet.map { ktFile to it }, usages)
            val problems = inspection.checkMethod(getter, InspectionManager.getInstance(env.project), true)
            if (hasTargetUsage) assertNull("Kotlin reads consume the getter result", problems)
            else assertSame(getter.nameIdentifier, requireNotNull(problems).single().psiElement)
          }
          verify(kotlinDisk, hasTargetUsage = false)
          openDocument(caller, kotlinUsed, version = 1, revision = 4062L)
          try {
            env.liveIndex.refreshCurrentKtFile(caller)
            verify(kotlinUsed, hasTargetUsage = true)
            changeDocument(caller, kotlinUsed, kotlinDisk, version = 2, revision = 4063L)
            env.liveIndex.applyDocumentEdit(caller, null)
            verify(kotlinDisk, hasTargetUsage = false)
          } finally {
            closeDocument(caller)
          }
          assertEquals(javaText, Files.readAllBytes(target).decodeToString())
          assertEquals(kotlinDisk, Files.readAllBytes(caller).decodeToString())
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

  private data class OperatorControl(
      val anchor: String,
      val methodName: String,
      val nestedClass: String? = null,
      val usageAnchor: String = anchor,
  )

  private fun <T> readSearch(env: LiveAnalysisEnvironment, action: () -> T): T = AnalysisApiGuard.withAccess(ICancelChecker.NOOP) {
    ApplicationManager.getApplication().runReadAction(Computable {
      env.project.analysisRead {
        withJavaDiagnosticProgress(ICancelChecker.NOOP) {
          (FileBasedIndex.getInstance() as LiveFileBasedIndex).withIdQueryCache(action)
        }
      }
    })
  }

  private fun checkAcrossFiles(
      targetName: String,
      members: String,
      parameterTypes: List<String>,
      javaAccess: String,
      kotlinUse: String,
      kotlinAnchor: String,
      kotlinControl: String,
      kotlinUsageAnchor: String = kotlinAnchor,
      kotlinAdditionalAnchors: List<String> = emptyList(),
      localControl: OperatorControl? = null,
      javaResultSuffix: String = "",
      packageScoped: Boolean = false,
      verifyKotlin: ((PsiMethod, KtFile, String, Boolean) -> Unit)? = null,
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
            fun <T> read(action: () -> T): T = readSearch(env, action)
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
              if (verifyKotlin != null && kotlinText != kotlinDisk) {
                verifyKotlin(method, requireNotNull(env.liveIndex.getCurrentKtFile(kotlinCaller)), kotlinText, kotlinHit)
              }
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
                  val caller = requireNotNull(env.liveIndex.getCurrentKtFile(kotlinCaller))
                  fun addKotlinUsage(anchor: String, usageAnchor: String) {
                    val offset = kotlinText.indexOf(anchor)
                    val reference = requireNotNull(caller.findReferenceAt(offset)) { "$phase: no Kotlin reference at $offset ($anchor)" }
                    assertTrue("$phase: Kotlin reference at $offset must target ${method.name}", reference.isReferenceTo(method))
                    add(kotlinCaller.fileName.toString() to kotlinText.indexOf(usageAnchor))
                  }
                  addKotlinUsage(kotlinAnchor, kotlinUsageAnchor)
                  for (anchor in kotlinAdditionalAnchors) addKotlinUsage(anchor, anchor)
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
                fun expressionScope(ref: PsiReference): LocalSearchScope {
                  val element = ref.element
                  val parent = element.parent
                  return LocalSearchScope(when {
                    element is KtArrayAccessExpression || element is KtCallExpression || element is KtForExpression -> element
                    element is KtDestructuringDeclarationEntry || element is KtPropertyDelegate -> element
                    parent is KtWhenConditionInRange -> parent
                    else -> requireNotNull(PsiTreeUtil.getParentOfType(element, KtOperationExpression::class.java, false))
                  })
                }
                fun offsets(candidate: PsiMethod, scope: SearchScope): List<Int> =
                    MethodReferencesSearch.search(candidate, scope, true).findAll().map { ref ->
                      assertSame("$phase: reference outside caller", caller, ref.element.containingFile)
                      ref.element.textRange.startOffset + ref.rangeInElement.startOffset
                    }
                val controlUsageOffset = kotlinText.indexOf(control.usageAnchor)
                assertEquals("$phase: reverse search for ${controlMethod.name}", listOf(controlUsageOffset),
                    offsets(controlMethod, GlobalSearchScope.fileScope(caller)))
                val controlScope = expressionScope(controlRef)
                assertEquals("$phase: control expression scope for ${controlMethod.name}", listOf(controlUsageOffset),
                    offsets(controlMethod, controlScope))
                assertTrue("$phase: control expression scope leaked target", offsets(method, controlScope).isEmpty())
                if (kotlinHit) {
                  val offset = kotlinText.indexOf(kotlinAnchor)
                  val targetRef = requireNotNull(caller.findReferenceAt(offset))
                  val targetScope = expressionScope(targetRef)
                  assertEquals("$phase: target expression scope", listOf(kotlinText.indexOf(kotlinUsageAnchor)), offsets(method, targetScope))
                  assertTrue("$phase: target expression scope leaked control", offsets(controlMethod, targetScope).isEmpty())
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
