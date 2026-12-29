package com.solomonprime.edge.s6

import android.net.Uri
import android.os.Build
import okhttp3.ConnectionSpec
import okhttp3.OkHttpClient
import okhttp3.TlsVersion
import java.io.File
import java.io.FileInputStream
import java.security.KeyStore
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

/**
 * TLS transport factory for API 24+ edge nodes:
 * - Pins TLS 1.2 on Android 7.0-8.1 (API 24-28) and allows TLS 1.3 + 1.2 on API 29+.
 * - Merges the operator's staged local custom CA (solomonprime-ca.pem) with system CAs.
 * - Permits cleartext ONLY for loopback (127.0.0.1 / localhost) when USB adb-reverse tunneling.
 */
object EdgeTlsTransport {
    fun isLoopbackUrl(url: String): Boolean {
        val host = try {
            Uri.parse(url).host?.lowercase().orEmpty()
        } catch (_: Exception) {
            ""
        }
        return host == "127.0.0.1" || host == "localhost"
    }

    fun buildClient(
        caPemFile: File? = null,
        allowLoopbackCleartext: Boolean = false,
        readTimeoutSec: Long = 35L,
    ): OkHttpClient {
        val tlsVersions = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            arrayOf(TlsVersion.TLS_1_3, TlsVersion.TLS_1_2)
        } else {
            arrayOf(TlsVersion.TLS_1_2)
        }
        val tlsSpec = ConnectionSpec.Builder(ConnectionSpec.MODERN_TLS)
            .tlsVersions(*tlsVersions)
            .build()
        val specs = if (allowLoopbackCleartext) {
            listOf(tlsSpec, ConnectionSpec.CLEARTEXT)
        } else {
            listOf(tlsSpec)
        }

        val builder = OkHttpClient.Builder()
            .connectionSpecs(specs)
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(readTimeoutSec, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)

        if (caPemFile != null && caPemFile.isFile) {
            val tm = buildCompositeTrustManager(caPemFile)
            val sslProtocol = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) "TLSv1.3" else "TLSv1.2"
            val sslContext = SSLContext.getInstance(sslProtocol).apply {
                init(null, arrayOf(tm), null)
            }
            builder.sslSocketFactory(sslContext.socketFactory, tm)
        }
        return builder.build()
    }

    private fun buildCompositeTrustManager(caPemFile: File): X509TrustManager {
        val sysFactory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
        sysFactory.init(null as KeyStore?)
        val systemTm = sysFactory.trustManagers.filterIsInstance<X509TrustManager>().first()

        val cf = CertificateFactory.getInstance("X.509")
        val customKs = KeyStore.getInstance(KeyStore.getDefaultType()).apply { load(null, null) }
        FileInputStream(caPemFile).use { fis ->
            val certs = cf.generateCertificates(fis)
            var idx = 0
            for (c in certs) {
                customKs.setCertificateEntry("sp-local-ca-$idx", c)
                idx++
            }
        }
        val customFactory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
        customFactory.init(customKs)
        val customTm = customFactory.trustManagers.filterIsInstance<X509TrustManager>().first()

        return object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<out X509Certificate>, authType: String) {
                try {
                    customTm.checkClientTrusted(chain, authType)
                } catch (_: Exception) {
                    systemTm.checkClientTrusted(chain, authType)
                }
            }

            override fun checkServerTrusted(chain: Array<out X509Certificate>, authType: String) {
                try {
                    customTm.checkServerTrusted(chain, authType)
                } catch (_: Exception) {
                    systemTm.checkServerTrusted(chain, authType)
                }
            }

            override fun getAcceptedIssuers(): Array<X509Certificate> {
                return customTm.acceptedIssuers + systemTm.acceptedIssuers
            }
        }
    }
}
