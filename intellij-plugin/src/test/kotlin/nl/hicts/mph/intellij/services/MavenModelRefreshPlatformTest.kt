package nl.hicts.mph.intellij.services

import com.intellij.openapi.application.runWriteAction
import com.intellij.openapi.components.service
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VfsUtil
import com.intellij.testFramework.HeavyPlatformTestCase
import com.intellij.testFramework.PlatformTestUtil
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.jetbrains.idea.maven.project.MavenProjectsManager
import java.nio.file.Files

class MavenModelRefreshPlatformTest : HeavyPlatformTestCase() {
    fun testChangedPomUpdatesImportedVersionBeforeReportingSuccess() {
        val pomPath = getOrCreateProjectBaseDir().toNioPath().resolve("pom.xml")
        Files.writeString(pomPath, pomWithVersion("1.0-SNAPSHOT"))
        val pom = requireNotNull(LocalFileSystem.getInstance().refreshAndFindFileByNioFile(pomPath))
        val manager = MavenProjectsManager.getInstance(project)
        val service = project.service<MavenModelRefreshService>()

        manager.addManagedFilesOrUnignoreNoUpdate(listOf(pom))
        awaitMavenRefresh(service::reload)
        assertEquals("1.0-SNAPSHOT", manager.findProject(pom)?.mavenId?.version)

        runWriteAction { VfsUtil.saveText(pom, pomWithVersion("feature-1.0-SNAPSHOT")) }
        assertEquals("1.0-SNAPSHOT", manager.findProject(pom)?.mavenId?.version)

        awaitMavenRefresh { onSuccess, onFailure ->
            service.reloadChangedPoms(setOf(pom.path), onSuccess, onFailure)
        }
        assertEquals("feature-1.0-SNAPSHOT", manager.findProject(pom)?.mavenId?.version)
    }

    private fun awaitMavenRefresh(refresh: (() -> Unit, (Throwable) -> Unit) -> Unit) {
        var completed = false
        var failure: Throwable? = null
        refresh({ completed = true }, {
            failure = it
            completed = true
        })
        PlatformTestUtil.waitWithEventsDispatching("Waiting for Maven model refresh", { completed }, 60_000)
        failure?.let { throw AssertionError("Maven model refresh failed", it) }
    }

    private fun pomWithVersion(version: String) = """
        <project xmlns="http://maven.apache.org/POM/4.0.0">
          <modelVersion>4.0.0</modelVersion>
          <groupId>org.example</groupId>
          <artifactId>refresh-fixture</artifactId>
          <version>$version</version>
          <packaging>pom</packaging>
        </project>
    """.trimIndent()

    fun testReportsUnlinkedPomThroughPlatformCallback() {
        val pom = Files.createTempFile("mph-unlinked-", "-pom.xml")
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        var failure: Throwable? = null
        try {
            Files.writeString(pom, "<project/>")
            val file = requireNotNull(LocalFileSystem.getInstance().refreshAndFindFileByNioFile(pom))
            val service = MavenModelRefreshService(project, scope)
            service.reloadChangedPoms(setOf(file.path),
                { fail("An unlinked POM must not be synchronized") },
                { failure = it },
            )
            assertNull(failure)
            PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
            assertEquals("POM is no longer linked as a Maven project: ${file.path}", failure?.message)
        } finally {
            scope.cancel()
            Files.deleteIfExists(pom)
        }
    }
}
