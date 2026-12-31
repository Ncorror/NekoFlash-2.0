package ru.forum.adbfastboottool

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.nio.file.Files
import java.security.KeyStore
import java.security.cert.CertificateFactory
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Device gate for the platform half of the native wget TLS test. No network or root changes. */
@RunWith(AndroidJUnit4::class)
class BundledWgetTrustTest {
    @Test fun installedHelperUsesTheActiveAndroidTrustAnchors() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val native = File(ctx.applicationInfo.nativeLibraryDir)
        assertTrue(File(native, "libneko_tls.so").canExecute())
        val dir = Files.createTempDirectory(ctx.cacheDir.toPath(), "wget-ca-").toFile()
        try {
            val env = mutableMapOf("NEKO_TLS_CA_FILE" to "stale")
            TerminalTools(native, dir).configureDns(env)
            val snapshot = File(requireNotNull(env["NEKO_TLS_CA_FILE"]))
            assertEquals(dir.canonicalFile, snapshot.canonicalFile.parentFile)
            val certs = snapshot.inputStream().use {
                CertificateFactory.getInstance("X.509").generateCertificates(it).toSet()
            }
            val factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
            factory.init(null as KeyStore?)
            val actual = factory.trustManagers.filterIsInstance<X509TrustManager>().single().acceptedIssuers
            assertTrue(certs.isNotEmpty())
            assertEquals(actual.toSet(), certs)
        } finally {
            dir.deleteRecursively()
        }
    }
}
