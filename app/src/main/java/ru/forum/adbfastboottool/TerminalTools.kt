package ru.forum.adbfastboottool

import android.net.ConnectivityManager
import android.os.Build
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.KeyStore
import java.util.Base64
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

/** Only links live in app storage. PackageManager installs the executable files. */
internal class TerminalTools(
    private val nativeDir: File,
    private val root: File,
    private val connectivity: ConnectivityManager? = null,
) {
    private val bin = File(root, "bin")
    private val applets = File(root, "applets")

    private val installed by lazy {
        synchronized(lock) {
            val bash = link(bin, "bash", File(nativeDir, "libneko_bash.so"))
            link(bin, "simg2img", File(nativeDir, "libneko_simg2img.so"))
            for (name in listOf("img2simg", "lpunpack", "payload-dumper")) {
                link(bin, name, File(nativeDir, "libneko_images.so"))
            }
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

    // Use this app's active platform trust anchors, not a separately shipped
    // Mozilla bundle or a directory scan (which can miss Android CA removals).
    // Only expose the path after an atomic, complete export. On lookup failure
    // this launch gets no TLS roots: ordinary HTTP/DNS are still available.
    private fun configureTls(env: MutableMap<String, String>) = synchronized(lock) {
        env.remove("NEKO_TLS_CA_FILE")
        val file = File(root, "tls-ca.pem")
        runCatching {
            val factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
            factory.init(null as KeyStore?)
            val roots = factory.trustManagers.filterIsInstance<X509TrustManager>()
                .single().acceptedIssuers
            check(roots.isNotEmpty())
            val encoder = Base64.getMimeEncoder(64, byteArrayOf(10.toByte()))
            val pem = buildString {
                for (cert in roots) {
                    append("-----BEGIN CERTIFICATE-----\n")
                    append(encoder.encodeToString(cert.encoded))
                    append("\n-----END CERTIFICATE-----\n")
                }
            }
            if (!file.isFile || file.readText() != pem) {
                root.mkdirs()
                val tmp = File.createTempFile("tls-", ".tmp", root)
                try {
                    tmp.writeText(pem)
                    Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE)
                } finally {
                    tmp.delete()
                }
            }
            env["NEKO_TLS_CA_FILE"] = file.absolutePath
        }
        Unit
    }

    // musl has no Android resolver. Refresh the shared file before each
    // launch. Never translate Android Private DNS into cleartext queries.
    fun configureDns(env: MutableMap<String, String>) {
        configureTls(env)
        val manager = connectivity ?: return
        val file = File(root, "resolv.conf")
        synchronized(lock) {
            runCatching {
                val link = manager.activeNetwork?.let(manager::getLinkProperties)
                val privateDns = Build.VERSION.SDK_INT >= 28 && link?.isPrivateDnsActive == true
                val servers = if (privateDns) emptyList() else link?.dnsServers.orEmpty()
                val contents = servers.joinToString("") { "nameserver ${it.hostAddress}\n" }
                if (!file.isFile || file.readText() != contents) {
                    root.mkdirs()
                    val tmp = File.createTempFile("dns-", ".tmp", root)
                    try {
                        tmp.writeText(contents)
                        Files.move(tmp.toPath(), file.toPath(), java.nio.file.StandardCopyOption.ATOMIC_MOVE)
                    } finally {
                        tmp.delete()
                    }
                }
                env["NEKO_RESOLV_CONF"] = file.absolutePath
            }
        }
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
