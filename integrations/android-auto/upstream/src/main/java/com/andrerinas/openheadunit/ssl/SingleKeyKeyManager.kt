package com.andrerinas.openheadunit.ssl

import android.util.Base64
import java.io.ByteArrayInputStream
import java.net.Socket
import java.security.KeyFactory
import java.security.KeyStore
import java.security.Principal
import java.security.PrivateKey
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.PKCS8EncodedKeySpec
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLEngine
import javax.net.ssl.X509ExtendedKeyManager
import javax.net.ssl.X509KeyManager

class SingleKeyKeyManager(
    certificateChain: Array<X509Certificate>,
    privateKey: PrivateKey
) : X509ExtendedKeyManager() {
    constructor(
        certificate: X509Certificate,
        privateKey: PrivateKey
    ) : this(arrayOf(certificate), privateKey)

    private val delegate: X509KeyManager
    private val alias: String

    init {
        require(certificateChain.isNotEmpty()) { "Certificate chain must not be empty" }
        val ks = KeyStore.getInstance(KeyStore.getDefaultType())
        ks.load(null)
        ks.setCertificateEntry(DEFAULT_ALIAS, certificateChain.first())
        ks.setKeyEntry(DEFAULT_ALIAS, privateKey, charArrayOf(), certificateChain)
        alias = ks.aliases().toList().firstOrNull() ?: DEFAULT_ALIAS

        val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
        kmf.init(ks, charArrayOf())
        delegate = kmf.keyManagers[0] as X509KeyManager
    }

    override fun getClientAliases(keyType: String?, issuers: Array<out Principal>?): Array<String> =
        delegate.getClientAliases(keyType, issuers)

    override fun getServerAliases(keyType: String?, issuers: Array<out Principal>?): Array<String> =
        delegate.getServerAliases(keyType, issuers)

    override fun chooseServerAlias(keyType: String?, issuers: Array<out Principal>?, socket: Socket?): String? =
        delegate.chooseServerAlias(keyType, issuers, socket)

    override fun getCertificateChain(alias: String?): Array<X509Certificate>? =
        delegate.getCertificateChain(alias)

    override fun getPrivateKey(alias: String?): PrivateKey? =
        delegate.getPrivateKey(alias)

    override fun chooseClientAlias(keyType: Array<out String>?, issuers: Array<out Principal>?, socket: Socket?): String =
        alias

    override fun chooseEngineClientAlias(keyType: Array<out String>?, issuers: Array<out Principal>?, engine: SSLEngine?): String =
        alias

    override fun chooseEngineServerAlias(keyType: String?, issuers: Array<out Principal>?, engine: SSLEngine?): String =
        alias

    companion object {
        private const val DEFAULT_ALIAS = "defaultSingleKeyAlias"

        fun parseCertificate(bytes: ByteArray): X509Certificate =
            parseCertificateChain(bytes).first()

        fun parseCertificateChain(bytes: ByteArray): Array<X509Certificate> {
            val certs = CertificateFactory.getInstance("X.509")
                .generateCertificates(ByteArrayInputStream(bytes))
                .filterIsInstance<X509Certificate>()
            require(certs.isNotEmpty()) { "No X.509 certificates found" }
            return certs.toTypedArray()
        }

        fun parsePrivateKey(bytes: ByteArray): PrivateKey {
            val text = String(bytes, Charsets.UTF_8)
            val der = if (text.contains("BEGIN PRIVATE KEY")) {
                val clean = text
                    .replace("\r", "")
                    .replace("\n", "")
                    .replace("-----BEGIN PRIVATE KEY-----", "")
                    .replace("-----END PRIVATE KEY-----", "")
                Base64.decode(clean, Base64.DEFAULT)
            } else {
                bytes
            }
            val spec = PKCS8EncodedKeySpec(der)
            return runCatching {
                KeyFactory.getInstance("RSA").generatePrivate(spec)
            }.getOrElse {
                KeyFactory.getInstance("EC").generatePrivate(spec)
            }
        }
    }
}
