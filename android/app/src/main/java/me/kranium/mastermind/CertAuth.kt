package me.kranium.mastermind

import android.content.Context
import okhttp3.OkHttpClient
import java.io.InputStream
import java.security.KeyStore
import java.security.cert.Certificate
import java.security.cert.CertificateFactory
import java.util.concurrent.TimeUnit
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

// Task 1.7 — per-device mTLS. When the release pipeline bundles
// assets/mind-client.p12 (+ assets/mind-ca.crt, public), the phone presents
// its device cert on every hub connection: THE CERT IS THE IDENTITY (Caddy
// verifies it against the Mastermind CA; the hub maps the CN to the device
// row). No x-client-cn header is sent in this mode. Builds without the bundle
// keep the legacy header (transition mode until cutover).
object CertAuth {
    const val P12_ASSET = "mind-client.p12"
    const val CA_ASSET = "mind-ca.crt"
    // p12 passphrase — the bundle only contains a PUBLIC CA-signed client cert;
    // the APK ships both, so this is obfuscation, not secrecy.
    const val P12_PASS = "mind-pixel-cert"

    fun bundlePresent(ctx: Context): Boolean = runCatching {
        ctx.assets.open(P12_ASSET).use { true }
    }.getOrDefault(false)

    /** OkHttp client with the mTLS identity, or null when no bundle → legacy. */
    fun build(ctx: Context): OkHttpClient? {
        if (!bundlePresent(ctx)) return null
        return try {
            val p12 = KeyStore.getInstance("PKCS12").apply {
                load(ctx.assets.open(P12_ASSET), P12_PASS.toCharArray())
            }
            val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply {
                init(p12, P12_PASS.toCharArray())
            }

            // Trust: system CAs (Let's Encrypt chain on the hub) + the pinned
            // Mastermind CA as fallback — device identity is the CLIENT cert,
            // server trust stays standard.
            val defaultTm = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
                .apply { init(null as KeyStore?) }
                .trustManagers.filterIsInstance<X509TrustManager>().first()
            val caKs = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
                load(null)
                setCertificateEntry("mastermind-ca", caFromAssets(ctx))
            }
            val pinnedTm = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
                .apply { init(caKs) }
                .trustManagers.filterIsInstance<X509TrustManager>().first()
            val composite = object : X509TrustManager {
                override fun checkClientTrusted(chain: Array<java.security.cert.X509Certificate>, authType: String) =
                    defaultTm.checkClientTrusted(chain, authType)

                override fun checkServerTrusted(chain: Array<java.security.cert.X509Certificate>, authType: String) {
                    try {
                        defaultTm.checkServerTrusted(chain, authType)
                    } catch (_: Exception) {
                        pinnedTm.checkServerTrusted(chain, authType)
                    }
                }

                override fun getAcceptedIssuers(): Array<java.security.cert.X509Certificate> =
                    defaultTm.acceptedIssuers
            }

            val sslContext = SSLContext.getInstance("TLS").apply {
                init(kmf.keyManagers, arrayOf(composite), null)
            }
            OkHttpClient.Builder()
                .sslSocketFactory(sslContext.socketFactory, composite)
                .pingInterval(20, TimeUnit.SECONDS)
                .connectTimeout(15, TimeUnit.SECONDS)
                .build()
        } catch (_: Exception) {
            null // broken bundle → fall back to the legacy header build
        }
    }

    private fun caFromAssets(ctx: Context): Certificate =
        CertificateFactory.getInstance("X.509").generateCertificate(openQuietly(ctx, CA_ASSET))

    private fun openQuietly(ctx: Context, name: String): InputStream = ctx.assets.open(name)
}
