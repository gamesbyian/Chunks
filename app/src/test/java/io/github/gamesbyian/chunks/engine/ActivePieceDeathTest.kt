package io.github.gamesbyian.chunks.engine

import java.io.File
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.libtorrent4j.TorrentHandle

/** Kill only the disposable JVM after native dispatch. Never call Stop or flush the last piece. */
class ActivePieceDeathTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun abruptExitAfterDispatchRequiresIndependentColdAccounting() {
        DesktopLibtorrent.ensureLoaded()
        val classpath = listOf(ActivePieceDeathChild::class.java, ActivePiecePauseFixture::class.java,
            LocalResumeIdentity::class.java, TorrentHandle::class.java, Unit::class.java,
            org.junit.Assert::class.java, org.hamcrest.Matcher::class.java).map {
            File(it.protectionDomain.codeSource.location.toURI()).absolutePath
        }.distinct().joinToString(File.pathSeparator)
        for (family in 1..3) {
            val root = temp.newFolder("family-$family")
            val log = File(root, "child.log")
            val process = ProcessBuilder(File(System.getProperty("java.home"), "bin/java").absolutePath,
                "-Dlibtorrent4j.jni.path=" + requireNotNull(System.getProperty("libtorrent4j.jni.path")),
                "-cp", classpath, ActivePieceDeathChild::class.java.name, root.path, family.toString())
                .redirectErrorStream(true).redirectOutput(log).start()
            try {
                assertTrue("Native child timed out for family $family", process.waitFor(75, TimeUnit.SECONDS))
                assertEquals(log.readText(), 73, process.exitValue())
            } finally {
                if (process.isAlive) process.destroyForcibly().waitFor(5, TimeUnit.SECONDS)
            }
            ActivePiecePauseFixture.exercise(root, family, recovering = true)
        }
    }
}

object ActivePieceDeathChild {
    @JvmStatic fun main(args: Array<String>) {
        ActivePiecePauseFixture.exercise(File(args[0]), args[1].toInt()) { Runtime.getRuntime().halt(73) }
        error("The native dispatch was not exercised")
    }
}
