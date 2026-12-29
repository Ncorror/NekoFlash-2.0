package ru.forum.adbfastboottool

import java.io.File
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Run the production uncaught hook in a disposable JVM, not Gradle's test JVM. */
class DiagnosticCrashWorkerTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun missingPlatformHandlerStillEmitsStackAndTerminatesAfterWritingCrashMarker() {
        val directory = temporary.newFolder()
        // Gradle loads test classes in a separate loader; java.class.path alone
        // only locates its worker. Select the actual fixture, app and stdlib roots.
        val classpath = listOf(DiagnosticCrashWorkerProbe::class.java, DiagnosticCrashMarker::class.java, Unit::class.java)
            .map { File(it.protectionDomain.codeSource.location.toURI()).absolutePath }
            .distinct().joinToString(File.pathSeparator)
        val java = File(System.getProperty("java.home"), "bin/java").absolutePath
        val process = ProcessBuilder(java, "-cp", classpath,
            DiagnosticCrashWorkerProbe::class.java.name, directory.absolutePath)
            .redirectErrorStream(true).start()
        try {
            assertTrue("fatal worker did not terminate", process.waitFor(10, TimeUnit.SECONDS))
            val stderr = process.inputStream.bufferedReader().use { it.readText() }
            assertEquals(10, process.exitValue())
            assertTrue(stderr, stderr.contains("synthetic uncaught worker failure"))
            assertTrue(stderr, stderr.contains(DiagnosticCrashWorkerProbe::class.java.name))
            val marker = directory.listFiles().orEmpty().single().readText()
            assertTrue(marker.contains("Thread: worker-fixture"))
            assertTrue(marker.contains("synthetic uncaught worker failure"))
        } finally { if (process.isAlive) process.destroyForcibly() }
    }
}

object DiagnosticCrashWorkerProbe {
    @JvmStatic fun main(args: Array<String>) {
        Thread.setDefaultUncaughtExceptionHandler(null)
        DiagnosticCrashMarker.install(File(args.single()), "probe-build")
        Thread({ error("synthetic uncaught worker failure") }, "worker-fixture").apply { start(); join() }
    }
}
