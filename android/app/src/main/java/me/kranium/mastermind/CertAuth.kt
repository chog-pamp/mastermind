package me.kranium.mastermind

import android.content.Context
import okhttp3.OkHttpClient
import java.io.File
import java.io.InputStream
import java.math.BigInteger
import java.net.Socket
import java.security.AlgorithmParameters
import java.security.KeyFactory
import java.security.KeyStore
import java.security.PrivateKey
import java.security.cert.Certificate
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.ECPrivateKeySpec
import java.util.Base64
import java.util.concurrent.TimeUnit
import javax.net.ssl.KeyManager
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509ExtendedKeyManager
import javax.net.ssl.X509TrustManager

// Task 1.7 — per-device mTLS. When the release pipeline bundles
// assets/mind-client.p12 (+ assets/mind-ca.crt, public), the phone presents
// its device cert on every hub connection: THE CERT IS THE IDENTITY (Caddy
// verifies it against the Mastermind CA; the hub maps the CN to the device
// row). No x-client-cn header is sent in this mode. Builds without the bundle
// keep the legacy header (transition mode until cutover).
// Task 1.5 — QR onboarding: a device that accepted an enrollment bundle gets
// cert/key/CA PEMs written into filesDir/enroll/, which take precedence over
// the CI-bundled asset p12 (the asset is the pixel's identity; enrolled files
// are per-installation, and a re-enroll overwrites them). The enrolled
// identity is parsed without extra libraries: PKCS8 EC key → minimal DER walk
// → KeyFactory, cert chain → direct X509KeyManager (no KeyStore round-trip).
object CertAuth {
    const val P12_ASSET = "mind-client.p12"
    const val CA_ASSET = "mind-ca.crt"
    // p12 passphrase — the bundle only contains a PUBLIC CA-signed client cert;
    // the APK ships both, so this is obfuscation, not secrecy.
    const val P12_PASS = "mind-pixel-cert"

    // Task 1.5: enrolled identity files (written by Enroll.acceptBundle).
    const val ENROLL_DIR = "enroll"
    const val ENROLL_CERT = "client.crt"
    const val ENROLL_KEY = "client.key"
    const val ENROLL_CA = "ca.crt"

    fun enrollDir(ctx: Context): File = File(ctx.filesDir, ENROLL_DIR)

    fun enrolledPresent(ctx: Context): Boolean {
        val d = enrollDir(ctx)
        return File(d, ENROLL_CERT).isFile && File(d, ENROLL_KEY).isFile && File(d, ENROLL_CA).isFile
    }

    fun bundlePresent(ctx: Context): Boolean = runCatching {
        ctx.assets.open(P12_ASSET).use { true }
    }.getOrDefault(false)

    /** OkHttp client with the mTLS identity, or null when no identity → legacy. */
    fun build(ctx: Context): OkHttpClient? = tls(ctx)?.let { (ssl, tm) ->
        try {
            OkHttpClient.Builder()
                .sslSocketFactory(ssl.socketFactory, tm)
                .pingInterval(20, TimeUnit.SECONDS)
                .connectTimeout(15, TimeUnit.SECONDS)
                .build()
        } catch (_: Exception) {
            null // broken identity → fall back to the legacy header build
        }
    }

    /** SSLContext + trust manager for ad-hoc HTTPS calls (POST /enroll). */
    fun tls(ctx: Context): Pair<SSLContext, X509TrustManager>? = try {
        if (enrolledPresent(ctx)) {
            // Task 1.5: enrolled identity wins over the CI-bundled asset — a
            // device that joined via QR speaks as ITS OWN cert.
            val d = enrollDir(ctx)
            val key = pkcs8EcKey(File(d, ENROLL_KEY).readText())
            val cf = CertificateFactory.getInstance("X.509")
            val chain = cf.generateCertificates(File(d, ENROLL_CERT).inputStream())
                .toList().map { it as X509Certificate }.toTypedArray()
            val km: KeyManager = PemKeyManager(key, chain)
            val tm = compositeTrust(caFrom(File(d, ENROLL_CA)))
            val ssl = SSLContext.getInstance("TLS").apply { init(arrayOf(km), arrayOf(tm), null) }
            ssl to tm
        } else if (bundlePresent(ctx)) {
            val p12 = KeyStore.getInstance("PKCS12").apply {
                load(ctx.assets.open(P12_ASSET), P12_PASS.toCharArray())
            }
            val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply {
                init(p12, P12_PASS.toCharArray())
            }
            val tm = compositeTrust(caFromAssets(ctx))
            val ssl = SSLContext.getInstance("TLS").apply { init(kmf.keyManagers, arrayOf(tm), null) }
            ssl to tm
        } else {
            null
        }
    } catch (_: Exception) {
        null // broken identity → fall back to the legacy header build
    }

    // Trust: system CAs (Let's Encrypt chain on the hub) + the pinned
    // Mastermind CA as fallback — device identity is the CLIENT cert,
    // server trust stays standard.
    private fun compositeTrust(ca: Certificate): X509TrustManager {
        val defaultTm = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
            .apply { init(null as KeyStore?) }
            .trustManagers.filterIsInstance<X509TrustManager>().first()
        val caKs = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
            load(null)
            setCertificateEntry("mastermind-ca", ca)
        }
        val pinnedTm = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
            .apply { init(caKs) }
            .trustManagers.filterIsInstance<X509TrustManager>().first()
        return object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) =
                defaultTm.checkClientTrusted(chain, authType)

            override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {
                try {
                    defaultTm.checkServerTrusted(chain, authType)
                } catch (_: Exception) {
                    pinnedTm.checkServerTrusted(chain, authType)
                }
            }

            override fun getAcceptedIssuers(): Array<X509Certificate> = defaultTm.acceptedIssuers
        }
    }

    /** Direct X509KeyManager over a parsed PEM identity — no KeyStore round-trip. */
    private class PemKeyManager(
        private val key: PrivateKey,
        private val chain: Array<X509Certificate>,
    ) : X509ExtendedKeyManager() {
        override fun chooseClientAlias(
            keyTypes: Array<out String>?,
            issuers: Array<out java.security.Principal>?,
            socket: Socket?,
        ): String = ALIAS

        override fun chooseServerAlias(
            keyType: String?,
            issuers: Array<out java.security.Principal>?,
            socket: Socket?,
        ): String? = null

        override fun getClientAliases(keyType: String?, issuers: Array<out java.security.Principal>?): Array<String> =
            arrayOf(ALIAS)

        override fun getServerAliases(keyType: String?, issuers: Array<out java.security.Principal>?): Array<String> =
            arrayOf()

        override fun getCertificateChain(alias: String?): Array<X509Certificate> = chain

        override fun getPrivateKey(alias: String?): PrivateKey = key

        companion object { const val ALIAS = "mastermind-identity" }
    }

    private fun caFromAssets(ctx: Context): Certificate =
        CertificateFactory.getInstance("X.509").generateCertificate(openQuietly(ctx, CA_ASSET))

    private fun caFrom(file: File): Certificate =
        CertificateFactory.getInstance("X.509").generateCertificate(file.inputStream())

    private fun openQuietly(ctx: Context, name: String): InputStream = ctx.assets.open(name)

    // --- PKCS8 PEM EC private key → PrivateKey (no BouncyCastle) -------------

    /** Minimal DER reader: next() consumes TAG+LEN, returns (tag, off, len). */
    private class Der(private val d: ByteArray, var pos: Int = 0) {
        fun next(): Triple<Int, Int, Int> {
            val tag = d[pos++].toInt() and 0xff
            require(tag and 0x1f != 0x1f) { "multi-byte DER tag unsupported" }
            val len0 = d[pos++].toInt() and 0xff
            val len = if (len0 < 0x80) len0 else {
                var v = 0
                repeat(len0 and 0x7f) { v = (v shl 8) or (d[pos++].toInt() and 0xff) }
                v
            }
            return Triple(tag, pos, len).also { pos += len }
        }

        fun value(t: Triple<Int, Int, Int>): ByteArray = d.sliceArray(t.second until t.second + t.third)
    }

    private val EC_PUBLIC_KEY_OID = byteArrayOf(
        0x2A, 0x86.toByte(), 0x48, 0xCE.toByte(), 0x3D, 0x02, 0x01)
    private val PRIME256V1_OID = byteArrayOf(
        0x2A, 0x86.toByte(), 0x48, 0xCE.toByte(), 0x3D, 0x03, 0x01, 0x07)

    private fun ecParams() = AlgorithmParameters.getInstance("EC").apply {
        init(java.security.spec.ECGenParameterSpec("secp256r1"))
    }.getParameterSpec(java.security.spec.ECParameterSpec::class.java)

    /**
     * Read the 32-byte scalar `d` out of an RFC 5915 ECPrivateKey SEQUENCE:
     * SEQ { INTEGER 1, OCTET STRING d, [0] params, [1] pubkey }.
     */
    private fun scalarFromEcPrivateKey(der: ByteArray): ByteArray {
        val outer = Der(der)
        val top = outer.next()
        require(top.first == 0x30) { "ECPrivateKey is not a SEQUENCE" }
        val inner = Der(der, top.second)
        val ver = inner.next()
        require(ver.first == 0x02) { "ECPrivateKey missing version" }
        val key = inner.next()
        require(key.first == 0x04) { "ECPrivateKey missing privateKey OCTET STRING" }
        val d = inner.value(key)
        require(d.size == 32) { "unexpected EC scalar length ${d.size}" }
        return d
    }

    /**
     * Parse an UNENCRYPTED EC private key — PKCS#8 "BEGIN PRIVATE KEY" (what
     * `openssl genpkey` emits) or SEC1 "BEGIN EC PRIVATE KEY". Only prime256v1
     * is accepted — the curve the Mastermind CA fleet uses.
     *
     * PKCS#8 (RFC 5958): SEQ { INTEGER 0, SEQ { OID id-ecPublicKey, OID
     * prime256v1 }, OCTET STRING privateKey }. `openssl genpkey` puts a full
     * RFC 5915 ECPrivateKey SEQUENCE inside that OCTET STRING (INTEGER 1,
     * OCTET STRING d, [0] params, [1] pubkey) — NOT the raw scalar. Older
     * emitters may put the raw 32-byte scalar there; both are accepted.
     */
    fun pkcs8EcKey(pem: String): PrivateKey {
        val b64 = pem.lineSequence().filter { !it.startsWith("-----") }.joinToString("")
        val der = Base64.getMimeDecoder().decode(b64)
        val d: ByteArray
        if (pem.contains("BEGIN EC PRIVATE KEY")) {
            // SEC1: the whole file is the ECPrivateKey SEQUENCE.
            d = scalarFromEcPrivateKey(der)
        } else {
            val outer = Der(der)
            val top = outer.next()
            require(top.first == 0x30) { "not a PKCS8 SEQUENCE" }
            val inner = Der(der, top.second)
            val ver = inner.next()
            require(ver.first == 0x02) { "not a PKCS8 key" }
            val alg = inner.next()
            require(alg.first == 0x30) { "missing AlgorithmIdentifier" }
            val algDer = Der(der, alg.second)
            val oid = algDer.next()
            require(oid.first == 0x06) { "missing algorithm OID" }
            require(der.sliceArray(oid.second until oid.second + oid.third)
                .contentEquals(EC_PUBLIC_KEY_OID)) {
                "not an EC key"
            }
            val curve = algDer.next()
            require(curve.first == 0x06 && der.sliceArray(curve.second until curve.second + curve.third)
                .contentEquals(PRIME256V1_OID)) {
                "only prime256v1 supported"
            }
            val keyOct = inner.next()
            require(keyOct.first == 0x04) { "missing private key octet string" }
            val octets = inner.value(keyOct)
            d = if (octets.size == 32) {
                octets // raw scalar (pre-genpkey emitter)
            } else {
                scalarFromEcPrivateKey(octets)
            }
        }
        require(d.size == 32) { "unexpected EC scalar length ${d.size}" }
        return KeyFactory.getInstance("EC")
            .generatePrivate(ECPrivateKeySpec(BigInteger(1, d), ecParams()))
    }
}
