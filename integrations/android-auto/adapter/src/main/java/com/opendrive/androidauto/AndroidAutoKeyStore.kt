package com.opendrive.androidauto

import android.content.Context
import android.net.Uri
import android.util.Base64
import com.andrerinas.openheadunit.ssl.SingleKeyKeyManager
import org.bouncycastle.asn1.pkcs.PrivateKeyInfo
import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.asn1.x509.SubjectPublicKeyInfo
import org.bouncycastle.cert.X509v3CertificateBuilder
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter
import org.bouncycastle.jce.provider.BouncyCastleProvider
import org.bouncycastle.openssl.PEMKeyPair
import org.bouncycastle.openssl.PEMParser
import org.bouncycastle.openssl.jcajce.JcaPEMKeyConverter
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder
import java.io.StringReader
import java.math.BigInteger
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Date

/**
 * Provides the client X.509 certificate and RSA private key for AAP TLS authentication.
 * Uses user-imported URIs when configured, or generates and persists a local RSA-2048
 * self-signed certificate without bundling static private keys in source.
 */
object AndroidAutoKeyStore {
    private const val PREFS = "opendrive_aa_keystore"
    private const val KEY_CERT_B64 = "aa_cert_der_b64"
    private const val KEY_PRIV_B64 = "aa_priv_pkcs8_b64"

    fun validateCredentials(
        context: Context,
        certUri: String,
        keyUri: String
    ): Result<Unit> = runCatching {
        require(certUri.isNotBlank()) { "Select an Android Auto certificate file" }
        require(keyUri.isNotBlank()) { "Select an Android Auto private key file" }
        val certBytes = context.contentResolver.openInputStream(Uri.parse(certUri))?.use { it.readBytes() }
            ?: error("Cannot open Android Auto certificate URI")
        val keyBytes = context.contentResolver.openInputStream(Uri.parse(keyUri))?.use { it.readBytes() }
            ?: error("Cannot open Android Auto private key URI")
        val chain = SingleKeyKeyManager.parseCertificateChain(certBytes)
        val leaf = chain.firstOrNull() ?: error("No X.509 certificate found in file")
        val priv = parseFlexiblePrivateKey(keyBytes)
        val sigAlg = when (priv.algorithm.uppercase()) {
            "EC", "ECDSA" -> "SHA256withECDSA"
            else -> "SHA256withRSA"
        }
        val probe = "opendrive-key-check".toByteArray()
        val sig = java.security.Signature.getInstance(sigAlg).run {
            initSign(priv)
            update(probe)
            sign()
        }
        val verified = java.security.Signature.getInstance(sigAlg).run {
            initVerify(leaf.publicKey)
            update(probe)
            verify(sig)
        }
        require(verified) { "Certificate public key does not match private key" }
    }

    fun loadKeyManager(
        context: Context,
        certUri: String,
        keyUri: String
    ): SingleKeyKeyManager {
        if (certUri.isNotBlank() && keyUri.isNotBlank()) {
            val certBytes = context.contentResolver.openInputStream(Uri.parse(certUri))?.use { it.readBytes() }
                ?: error("Cannot open Android Auto certificate URI")
            val keyBytes = context.contentResolver.openInputStream(Uri.parse(keyUri))?.use { it.readBytes() }
                ?: error("Cannot open Android Auto private key URI")
            return SingleKeyKeyManager(
                SingleKeyKeyManager.parseCertificateChain(certBytes),
                parseFlexiblePrivateKey(keyBytes)
            )
        }
        return loadOrGenerateLocal(context)
    }

    internal fun parseFlexiblePrivateKey(bytes: ByteArray): PrivateKey {
        val text = String(bytes, Charsets.UTF_8)
        if (text.contains("-----BEGIN ")) {
            val converter = JcaPEMKeyConverter()
            PEMParser(StringReader(text)).use { parser ->
                while (true) {
                    val obj = parser.readObject() ?: break
                    when (obj) {
                        is PEMKeyPair -> return converter.getKeyPair(obj).private
                        is PrivateKeyInfo -> return converter.getPrivateKey(obj)
                    }
                }
            }
        }
        return SingleKeyKeyManager.parsePrivateKey(bytes)
    }

    private fun loadOrGenerateLocal(context: Context): SingleKeyKeyManager {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val certB64 = prefs.getString(KEY_CERT_B64, null)
        val privB64 = prefs.getString(KEY_PRIV_B64, null)
        if (certB64 != null && privB64 != null) {
            runCatching {
                val cert = SingleKeyKeyManager.parseCertificate(Base64.decode(certB64, Base64.NO_WRAP))
                val keySpec = PKCS8EncodedKeySpec(Base64.decode(privB64, Base64.NO_WRAP))
                val priv = KeyFactory.getInstance("RSA").generatePrivate(keySpec)
                return SingleKeyKeyManager(cert, priv)
            }
        }
        val (cert, priv) = generateSelfSignedPair()
        prefs.edit()
            .putString(KEY_CERT_B64, Base64.encodeToString(cert.encoded, Base64.NO_WRAP))
            .putString(KEY_PRIV_B64, Base64.encodeToString(priv.encoded, Base64.NO_WRAP))
            .apply()
        return SingleKeyKeyManager(cert, priv)
    }

    private fun generateSelfSignedPair(): Pair<X509Certificate, PrivateKey> {
        val kpg = KeyPairGenerator.getInstance("RSA")
        kpg.initialize(2048, SecureRandom())
        val pair = kpg.generateKeyPair()
        val now = System.currentTimeMillis()
        val notBefore = Date(now - 60_000L)
        val notAfter = Date(now + 10L * 365L * 24L * 3600L * 1000L)
        val subject = X500Name("CN=OpenDrive Headunit,O=OpenDrive")
        val serial = BigInteger(64, SecureRandom()).abs().max(BigInteger.ONE)
        val spki = SubjectPublicKeyInfo.getInstance(pair.public.encoded)
        val builder = X509v3CertificateBuilder(
            subject,
            serial,
            notBefore,
            notAfter,
            subject,
            spki
        )
        val signer = JcaContentSignerBuilder("SHA256withRSA").build(pair.private)
        val holder = builder.build(signer)
        val cert = JcaX509CertificateConverter()
            .setProvider(BouncyCastleProvider())
            .getCertificate(holder)
        return cert to pair.private
    }
}
