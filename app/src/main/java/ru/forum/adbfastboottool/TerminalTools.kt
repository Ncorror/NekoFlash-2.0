package ru.forum.adbfastboottool

import java.io.File
import java.nio.file.Files

/** Only links live in app storage. PackageManager installs the executable files. */
internal class TerminalTools(private val nativeDir: File, private val root: File) {
    private val bin = File(root, "bin")
    private val applets = File(root, "applets")

    private val installed by lazy {
        synchronized(lock) {
            val bash = link(bin, "bash", File(nativeDir, "libneko_bash.so"))
            val box = File(nativeDir, "libneko_busybox.so")
            if (link(bin, "busybox", box) != null) {
                for (name in commands) link(applets, name, box)
            }
            bash
        }
    }

    val bash: File? get() = installed

    fun path(system: List<String>): String {
        installed
        return (listOf(bin.absolutePath) + system + applets.absolutePath).joinToString(":")
    }

    // Package paths change on update. All sessions share the same link directory.
    private fun link(directory: File, name: String, target: File): File? {
        if (!target.isFile || !target.canExecute()) return null
        directory.mkdirs()
        val path = File(directory, name).toPath()
        if (Files.isSymbolicLink(path)) {
            if (Files.readSymbolicLink(path) == target.toPath()) return path.toFile()
            Files.delete(path)
        } else if (Files.exists(path)) {
            return null
        }
        return Files.createSymbolicLink(path, target.toPath()).toFile()
    }

    private companion object {
        val lock = Any()
        val commands = listOf(
            "awk", "sed", "grep", "find", "xargs", "sort", "uniq", "cut", "tr", "strings",
            "tar", "unzip", "gzip", "gunzip", "bzip2", "bunzip2", "unxz", "xzcat", "zcat",
            "sha256sum", "sha512sum", "base64", "hexdump", "xxd", "diff", "du", "df",
            "wget", "nc", "nslookup", "traceroute", "netstat", "ip",
        )
    }
}
