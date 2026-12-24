package io.github.gamesbyian.chunks.storage

import java.io.File
import java.net.ServerSocket
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue

/** A disposable OpenSSH server on loopback with its own keys, for this process's user only. */
internal class LocalOpenSsh(private val work: File, options: String = "",
                            val user: String = System.getProperty("user.name")) : AutoCloseable {
    val port = ServerSocket(0).use { it.localPort }
    val pin: String
    val log = File(work, "log")
    private val process: Process

    init {
        val server = File("/usr/sbin/sshd")
        assumeTrue("Needs OpenSSH server", server.canExecute() && File("/usr/bin/ssh-keygen").canExecute())
        fun keygen(name: String) = assertEquals(0, ProcessBuilder("/usr/bin/ssh-keygen", "-q", "-N", "", "-t", "ed25519",
            "-f", File(work, name).path).redirectErrorStream(true).start().waitFor())
        keygen("host"); keygen("user")
        File(work, "authorized").writeText(File(work, "user.pub").readText())
        File(work, "config").writeText("ListenAddress 127.0.0.1\nPort $port\nHostKey $work/host\nPidFile none\n" +
            "AuthorizedKeysFile $work/authorized\nStrictModes no\nUsePAM no\nPasswordAuthentication no\nSubsystem sftp internal-sftp\n$options")
        File("/run/sshd").let { if (!it.exists()) it.mkdirs() }
        process = ProcessBuilder(server.path, "-D", "-e", "-f", "$work/config").redirectErrorStream(true).redirectOutput(log).start()
        val printed = ProcessBuilder("/usr/bin/ssh-keygen", "-lf", "$work/host.pub").start()
        pin = printed.inputStream.bufferedReader().readText().split(' ')[1]
    }

    val login = SftpDelivery.Login { ssh, name -> ssh.authPublickey(name, "$work/user") }

    fun <T : Any> untilReady(read: () -> T?): T {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (true) {
            runCatching(read).getOrNull()?.let { return it }
            check(System.nanoTime() < deadline) { log.readText() }
            Thread.sleep(50)
        }
    }

    override fun close() {
        process.destroy()
        process.waitFor(5, TimeUnit.SECONDS)
    }
}
