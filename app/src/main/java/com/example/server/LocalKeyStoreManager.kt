package com.example.server

import android.content.Context
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.math.BigInteger
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.SecureRandom
import java.util.Date
import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.asn1.x509.Extension
import org.bouncycastle.asn1.x509.GeneralName
import org.bouncycastle.asn1.x509.GeneralNames
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder

data class LocalTlsMaterial(
    val keyStore: KeyStore,
    val keyAlias: String,
    val password: CharArray
)

/**
 * Generates and caches a local PKCS12 keystore on-device so the embedded Ktor Netty server
 * can optionally serve HTTPS/WSS on port 8443 alongside primary HTTP/WS on port 8080.
 */
object LocalKeyStoreManager {

    private const val KEYSTORE_FILE_NAME = "dexlink_local.p12"
    private const val KEY_ALIAS = "dexlink"
    private const val STORE_PASSWORD = "dexlink_local_p12"

    fun loadOrCreate(context: Context, currentIp: String?): LocalTlsMaterial? {
        return try {
            val file = File(context.filesDir, KEYSTORE_FILE_NAME)
            val passwordChars = STORE_PASSWORD.toCharArray()

            if (file.exists() && file.length() > 0L) {
                val existing = KeyStore.getInstance("PKCS12")
                FileInputStream(file).use { fis ->
                    existing.load(fis, passwordChars)
                }
                if (existing.containsAlias(KEY_ALIAS)) {
                    return LocalTlsMaterial(existing, KEY_ALIAS, passwordChars)
                }
            }

            val keyPairGen = KeyPairGenerator.getInstance("RSA").apply {
                initialize(2048, SecureRandom())
            }
            val keyPair = keyPairGen.generateKeyPair()

            val now = System.currentTimeMillis()
            val notBefore = Date(now - 24L * 60L * 60L * 1000L)
            val notAfter = Date(now + 3650L * 24L * 60L * 60L * 1000L)
            val serial = BigInteger(64, SecureRandom()).abs()
            val subject = X500Name("CN=DeXLink Local, O=DeXLink, C=PT")

            val certBuilder = JcaX509v3CertificateBuilder(
                subject,
                serial,
                notBefore,
                notAfter,
                subject,
                keyPair.public
            )

            val sanEntries = mutableListOf(
                GeneralName(GeneralName.dNSName, "localhost"),
                GeneralName(GeneralName.dNSName, "*.nip.io"),
                GeneralName(GeneralName.iPAddress, "127.0.0.1"),
                GeneralName(GeneralName.iPAddress, "192.168.43.1")
            )
            if (!currentIp.isNullOrBlank() && currentIp != "192.168.43.1") {
                sanEntries.add(GeneralName(GeneralName.iPAddress, currentIp))
                sanEntries.add(GeneralName(GeneralName.dNSName, "${currentIp.replace('.', '-')}.nip.io"))
            }

            certBuilder.addExtension(
                Extension.subjectAlternativeName,
                false,
                GeneralNames(sanEntries.toTypedArray())
            )

            val signer = JcaContentSignerBuilder("SHA256WithRSAEncryption").build(keyPair.private)
            val certHolder = certBuilder.build(signer)
            val certificate = JcaX509CertificateConverter().getCertificate(certHolder)

            val keyStore = KeyStore.getInstance("PKCS12")
            keyStore.load(null, null)
            keyStore.setKeyEntry(KEY_ALIAS, keyPair.private, passwordChars, arrayOf(certificate))

            FileOutputStream(file).use { fos ->
                keyStore.store(fos, passwordChars)
            }

            LocalTlsMaterial(keyStore, KEY_ALIAS, passwordChars)
        } catch (_: Throwable) {
            null
        }
    }
}
