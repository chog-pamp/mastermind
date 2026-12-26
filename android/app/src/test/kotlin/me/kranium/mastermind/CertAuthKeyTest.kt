package me.kranium.mastermind

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.KeyFactory
import java.security.Signature
import java.security.spec.X509EncodedKeySpec
import java.util.Base64

/**
 * Task 3.8 regression: openssl `genpkey -algorithm EC -pkeyopt ec_paramgen_curve:P-256`
 * wraps a full RFC 5915 ECPrivateKey SEQUENCE inside the PKCS#8 privateKey OCTET
 * STRING. CertAuth.pkcs8EcKey used to require the OCTET STRING to be the raw
 * 32-byte scalar, so every enrolled phone silently fell back to the legacy
 * header path. These fixtures are real openssl output (throwaway keys).
 */
class CertAuthKeyTest {

    private val pkcs8Pem = "-----BEGIN PRIVATE KEY-----\n" +
        "MIGHAgEAMBMGByqGSM49AgEGCCqGSM49AwEHBG0wawIBAQQg3qx3N8J9WDPum2rq\n" +
        "jiKEALIgqu+qGA1LRCJMlgMz0/ehRANCAAQ0JbzgVieeddPG44clkC43HHYXk8R9\n" +
        "H/wnelkaXJokGXNGk6kTowvefqsjn4qb7RM7TBZs5gb3Xe7scNyzined\n" +
        "-----END PRIVATE KEY-----\n"

    private val sec1Pem = "-----BEGIN EC PRIVATE KEY-----\n" +
        "MHcCAQEEIN6sdzfCfVgz7ptq6o4ihACyIKrvqhgNS0QiTJYDM9P3oAoGCCqGSM49\n" +
        "AwEHoUQDQgAENCW84FYnnnXTxuOHJZAuNxx2F5PEfR/8J3pZGlyaJBlzRpOpE6ML\n" +
        "3n6rI5+Km+0TO0wWbOYG913u7HDcs4p3nQ==\n" +
        "-----END EC PRIVATE KEY-----\n"

    private val pubPem = "-----BEGIN PUBLIC KEY-----\n" +
        "MFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAENCW84FYnnnXTxuOHJZAuNxx2F5PE\n" +
        "fR/8J3pZGlyaJBlzRpOpE6ML3n6rI5+Km+0TO0wWbOYG913u7HDcs4p3nQ==\n" +
        "-----END PUBLIC KEY-----\n"

    private fun publicKey() = KeyFactory.getInstance("EC").generatePublic(
        X509EncodedKeySpec(
            Base64.getMimeDecoder().decode(
                pubPem.lineSequence().filter { !it.startsWith("-----") }.joinToString("")
            )
        )
    )

    private fun signAndVerify(key: java.security.PrivateKey) {
        val msg = "mastermind-enrollment-key-test".toByteArray()
        val sig = Signature.getInstance("SHA256withECDSA")
        sig.initSign(key)
        sig.update(msg)
        val signature = sig.sign()
        val ver = Signature.getInstance("SHA256withECDSA")
        ver.initVerify(publicKey())
        ver.update(msg)
        assertTrue("signature made with the parsed key must verify with the openssl public key", ver.verify(signature))
    }

    @Test
    fun parsesOpensslPkcs8P256Key() {
        val key = CertAuth.pkcs8EcKey(pkcs8Pem)
        assertArrayEquals("EC".toByteArray(), key.algorithm.toByteArray())
        signAndVerify(key)
    }

    @Test
    fun parsesSec1EcPrivateKey() {
        val key = CertAuth.pkcs8EcKey(sec1Pem)
        signAndVerify(key)
    }
}
