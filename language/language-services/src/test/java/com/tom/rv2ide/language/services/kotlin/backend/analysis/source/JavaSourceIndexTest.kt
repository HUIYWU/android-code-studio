package com.tom.rv2ide.language.services.kotlin.backend.analysis.source

import com.tom.rv2ide.app.BaseApplication
import com.tom.rv2ide.language.services.kotlin.backend.analysis.KotlinAnalysisTestSupport.fixturePath
import com.tom.rv2ide.language.services.kotlin.backend.analysis.KotlinAnalysisTestSupport.withWorkspace
import com.tom.rv2ide.projects.FileManager
import java.nio.file.Files
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = BaseApplication::class)
class JavaSourceIndexTest {

  @Test
  fun publishedSnapshotSurvivesNewerEditorTextAndColdBuildUntilClose() {
    withWorkspace {
      val root = fixturePath("app/src/main/java/com/tom/rv2ide/testing/kotlinfixture/app")
      val file = root.resolve("JavaIndexSubject.java")
      val packageName = "com.tom.rv2ide.testing.kotlinfixture.app"
      val disk = javaSource(packageName, "public class JavaIndexSubject {}")
      val capturedText = javaSource(packageName, "public class JavaIndexCapturedSubject {}")
      val latestText = javaSource(packageName, "public class JavaIndexLatestSubject {}")
      val index = JavaSourceIndex { listOf(root) }
      fun names() = index.classesBySimpleNamePrefix(":app", "JavaIndex", 10).map { it.simpleName }
      try {
        Files.write(file, disk.toByteArray(Charsets.UTF_8))
        assertEquals(listOf("JavaIndexSubject"), names())
        val filesBefore = index.sourceFiles(":app")
        assertTrue(filesBefore.contains(file))

        openDocument(file, capturedText, version = 1, revision = 1L)
        val captured = requireNotNull(FileManager.getActiveDocumentSnapshot(file))
        changeDocument(file, capturedText, latestText, version = 2, revision = 2L)
        index.invalidate()
        assertEquals("unpublished editor text must not enter a cold table", listOf("JavaIndexSubject"), names())
        val prepared = index.prepareDocument(captured)
        assertEquals("preparing an event must not publish its types", listOf("JavaIndexSubject"), names())
        index.publish(prepared)
        assertEquals(listOf("JavaIndexCapturedSubject"), names())
        index.invalidate()
        assertEquals("a cold table must reuse the published overlay", listOf("JavaIndexCapturedSubject"), names())

        index.publishDocument(requireNotNull(FileManager.getActiveDocumentSnapshot(file)))
        assertEquals(listOf("JavaIndexLatestSubject"), names())
        val invalidText = "package $packageName;\n\npublic class JavaIndexLatestSubject {"
        changeDocument(file, latestText, invalidText, version = 3, revision = 3L)
        index.publishDocument(requireNotNull(FileManager.getActiveDocumentSnapshot(file)))
        index.invalidate()
        assertEquals("an unparsable event must keep the last usable types", listOf("JavaIndexLatestSubject"), names())

        closeDocument(file)
        openDocument(file, capturedText, version = 1, revision = 4L)
        val closeUpdate = index.prepareClose(file)
        assertEquals("preparing CLOSE must not publish disk types", listOf("JavaIndexLatestSubject"), names())
        index.publish(closeUpdate)
        assertEquals("CLOSE must read disk even when the editor has reopened", listOf("JavaIndexSubject"), names())
        index.invalidate()
        assertEquals(listOf("JavaIndexSubject"), names())
        assertEquals(filesBefore, index.sourceFiles(":app"))
        index.publishDocument(requireNotNull(FileManager.getActiveDocumentSnapshot(file)))
        assertEquals(listOf("JavaIndexCapturedSubject"), names())
      } finally {
        closeDocument(file)
        Files.deleteIfExists(file)
        index.close()
      }
    }
  }

  @Test
  fun publishDocumentUpdatesEveryCachedModuleTableListingTheFile() {
    withWorkspace {
      val root = fixturePath("app/src/main/java/com/tom/rv2ide/testing/kotlinfixture/app")
      val file = root.resolve("JavaIndexSharedSubject.java")
      val packageName = "com.tom.rv2ide.testing.kotlinfixture.app"
      val index = JavaSourceIndex { listOf(root) }
      try {
        Files.write(
            file,
            javaSource(packageName, "public class JavaIndexSharedSubject {}")
                .toByteArray(Charsets.UTF_8),
        )
        assertTrue(
            ":app must index the public type",
            index.classesBySimpleNamePrefix(":app", "JavaIndexSharedSubject", 10)
                .any { it.simpleName == "JavaIndexSharedSubject" },
        )
        assertTrue(
            ":library must index the public type from the same root",
            index.classesBySimpleNamePrefix(":library", "JavaIndexSharedSubject", 10)
                .any { it.simpleName == "JavaIndexSharedSubject" },
        )

        openDocument(file, javaSource(packageName, "class JavaIndexSharedSubject {}"))
        index.publishDocument(requireNotNull(FileManager.getActiveDocumentSnapshot(file)))
        assertTrue(
            ":app must drop the package-private type",
            index.classesBySimpleNamePrefix(":app", "JavaIndexSharedSubject", 10).isEmpty(),
        )
        assertTrue(
            ":library must drop the package-private type",
            index.classesBySimpleNamePrefix(":library", "JavaIndexSharedSubject", 10).isEmpty(),
        )
        index.invalidate()
        assertTrue(index.classesBySimpleNamePrefix(":app", "JavaIndexSharedSubject", 10).isEmpty())
        assertTrue(index.classesBySimpleNamePrefix(":library", "JavaIndexSharedSubject", 10).isEmpty())
        index.publish(index.prepareClose(file))
        assertTrue(index.classesBySimpleNamePrefix(":app", "JavaIndexSharedSubject", 10).isNotEmpty())
        assertTrue(index.classesBySimpleNamePrefix(":library", "JavaIndexSharedSubject", 10).isNotEmpty())
      } finally {
        closeDocument(file)
        Files.deleteIfExists(file)
        index.close()
      }
    }
  }

  @Test
  fun invalidateDuringColdBuildDiscardsTheStaleWalk() {
    withWorkspace {
      val root = fixturePath("app/src/main/java/com/tom/rv2ide/testing/kotlinfixture/app")
      val file = root.resolve("JavaIndexRaceSubject.java")
      val packageName = "com.tom.rv2ide.testing.kotlinfixture.app"
      val firstBuildStarted = CountDownLatch(1)
      val releaseFirstBuild = CountDownLatch(1)
      val buildCount = AtomicInteger(0)
      val index = JavaSourceIndex {
        if (buildCount.incrementAndGet() == 1) {
          firstBuildStarted.countDown()
          assertTrue(
              "the first build must be released",
              releaseFirstBuild.await(10, TimeUnit.SECONDS),
          )
        }
        listOf(root)
      }
      val executor = Executors.newSingleThreadExecutor()
      try {
        Files.write(
            file,
            javaSource(packageName, "public class JavaIndexRaceSubject {}")
                .toByteArray(Charsets.UTF_8),
        )
        val firstQuery =
            executor.submit(Callable { index.classesInPackage(":app", packageName) })
        assertTrue("the cold build must start", firstBuildStarted.await(10, TimeUnit.SECONDS))
        index.invalidate()
        releaseFirstBuild.countDown()
        assertTrue(
            "a build racing with invalidate must not answer with the stale walk",
            firstQuery.get(10, TimeUnit.SECONDS).isEmpty(),
        )
        assertTrue(
            "the next query must rebuild against the current roots",
            index.classesInPackage(":app", packageName)
                .any { it.simpleName == "JavaIndexRaceSubject" },
        )
      } finally {
        releaseFirstBuild.countDown()
        executor.shutdownNow()
        Files.deleteIfExists(file)
        index.close()
      }
    }
  }

  @Test
  fun duplicateSourceRootsProduceOnePathEntry() {
    withWorkspace {
      val root = fixturePath("app/src/main/java/com/tom/rv2ide/testing/kotlinfixture/app")
      val file = root.resolve("JavaIndexDuplicateRootSubject.java")
      val packageName = "com.tom.rv2ide.testing.kotlinfixture.app"
      val index = JavaSourceIndex { listOf(root, root) }
      try {
        Files.write(
            file,
            javaSource(packageName, "public class JavaIndexDuplicateRootSubject {}")
                .toByteArray(Charsets.UTF_8),
        )
        val files = index.sourceFiles(":app")
        assertEquals(
            "an overlapping source root must not duplicate the file entry",
            1,
            files.count { it == file },
        )
        assertTrue(
            "the deduplicated file must still be parsed",
            index.classesBySimpleNamePrefix(":app", "JavaIndexDuplicateRootSubject", 10)
                .any { it.simpleName == "JavaIndexDuplicateRootSubject" },
        )
      } finally {
        Files.deleteIfExists(file)
        index.close()
      }
    }
  }

  @Test
  fun publishDuringColdBuildDiscardsTheWalkAndRebuildsFromOverlay() {
    withWorkspace {
      val root = fixturePath("app/src/main/java/com/tom/rv2ide/testing/kotlinfixture/app")
      val file = root.resolve("JavaIndexPublishRaceSubject.java")
      val packageName = "com.tom.rv2ide.testing.kotlinfixture.app"
      val firstBuildStarted = CountDownLatch(1)
      val releaseFirstBuild = CountDownLatch(1)
      val buildCount = AtomicInteger(0)
      val index = JavaSourceIndex {
        if (buildCount.incrementAndGet() == 1) {
          firstBuildStarted.countDown()
          assertTrue(releaseFirstBuild.await(10, TimeUnit.SECONDS))
        }
        listOf(root)
      }
      val executor = Executors.newSingleThreadExecutor()
      try {
        Files.write(file, javaSource(packageName, "public class JavaIndexPublishRaceSubject {}").toByteArray(Charsets.UTF_8))
        val firstQuery = executor.submit(Callable { index.classesInPackage(":app", packageName) })
        assertTrue(firstBuildStarted.await(10, TimeUnit.SECONDS))
        openDocument(file, javaSource(packageName, "public class JavaIndexPublishedSubject {}"))
        index.publishDocument(requireNotNull(FileManager.getActiveDocumentSnapshot(file)))
        releaseFirstBuild.countDown()
        assertTrue("a build crossing publication must be discarded", firstQuery.get(10, TimeUnit.SECONDS).isEmpty())
        assertEquals(
            listOf("JavaIndexPublishedSubject"),
            index.classesBySimpleNamePrefix(":app", "JavaIndex", 10).map { it.simpleName },
        )
      } finally {
        releaseFirstBuild.countDown()
        executor.shutdownNow()
        closeDocument(file)
        Files.deleteIfExists(file)
        index.close()
      }
    }
  }

  @Test
  fun removalAndMoveReleaseOverlaysBeforePathsAreReused() {
    withWorkspace {
      val root = fixturePath("app/src/main/java/com/tom/rv2ide/testing/kotlinfixture/app")
      val directory = root.resolve("javaIndexLifecycle")
      val movedDirectory = root.resolve("javaIndexMovedLifecycle")
      val file = directory.resolve("Subject.java")
      val movedFile = movedDirectory.resolve("Subject.java")
      val packageName = "com.tom.rv2ide.testing.kotlinfixture.app"
      val disk = javaSource(packageName, "public class JavaIndexLifecycleDisk {}")
      val overlay = javaSource(packageName, "public class JavaIndexLifecycleOverlay {}")
      val index = JavaSourceIndex { listOf(root) }
      fun names() = index.classesBySimpleNamePrefix(":app", "JavaIndexLifecycle", 10).map { it.simpleName }
      try {
        Files.createDirectories(directory)
        Files.write(file, disk.toByteArray(Charsets.UTF_8))
        openDocument(file, overlay)
        index.publishDocument(requireNotNull(FileManager.getActiveDocumentSnapshot(file)))
        assertEquals(listOf("JavaIndexLifecycleOverlay"), names())
        Files.move(directory, movedDirectory)
        index.removeUnder(directory)
        assertEquals(listOf("JavaIndexLifecycleDisk"), names())
        assertTrue(movedFile in index.sourceFiles(":app"))
        assertTrue(file !in index.sourceFiles(":app"))

        Files.createDirectories(directory)
        Files.write(file, disk.toByteArray(Charsets.UTF_8))
        index.invalidate()
        assertEquals("reusing the source path must not restore its old overlay", listOf("JavaIndexLifecycleDisk"), names())
        index.publishDocument(requireNotNull(FileManager.getActiveDocumentSnapshot(file)))
        assertTrue("JavaIndexLifecycleOverlay" in names())
        Files.delete(file)
        index.removeUnder(file)
        Files.write(file, disk.toByteArray(Charsets.UTF_8))
        index.invalidate()
        assertEquals("removing one file must also release its overlay", listOf("JavaIndexLifecycleDisk"), names())
      } finally {
        closeDocument(file)
        Files.deleteIfExists(file)
        Files.deleteIfExists(movedFile)
        Files.deleteIfExists(directory)
        Files.deleteIfExists(movedDirectory)
        index.close()
      }
    }
  }

  private fun javaSource(packageName: String, declaration: String): String =
      "package $packageName;\n\n$declaration\n"
}
