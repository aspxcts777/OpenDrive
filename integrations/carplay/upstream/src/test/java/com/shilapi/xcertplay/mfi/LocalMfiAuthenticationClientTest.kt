package com.shilapi.xcertplay.mfi

import org.bouncycastle.asn1.ASN1EncodableVector
import org.bouncycastle.asn1.ASN1Integer
import org.bouncycastle.asn1.ASN1Set
import org.bouncycastle.asn1.DERBitString
import org.bouncycastle.asn1.DERSequence
import org.bouncycastle.asn1.DERSet
import org.bouncycastle.asn1.pkcs.ContentInfo
import org.bouncycastle.asn1.pkcs.PKCSObjectIdentifiers
import org.bouncycastle.asn1.pkcs.SignedData
import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.asn1.x509.AlgorithmIdentifier
import org.bouncycastle.asn1.x509.SubjectPublicKeyInfo
import org.bouncycastle.asn1.x509.Time
import org.bouncycastle.asn1.x509.V3TBSCertificateGenerator
import org.bouncycastle.asn1.x9.X9ObjectIdentifiers
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.math.BigInteger
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec
import java.util.Date

class LocalMfiAuthenticationClientTest {

    @Test
    fun selectsLeafCertificateMatchingPrivateKeyWhenChainIsReversed() {
        val rootKp = generateEcKeyPair()
        val leafKp = generateEcKeyPair()

        val rootCert = buildSelfSignedEcCertificate("CN=Test MFi Root", rootKp, 1L)
        val leafCert = buildSelfSignedEcCertificate("CN=Test MFi Leaf", leafKp, 2L)

        // Place root first and leaf second to ensure key-matching doesn't blindly pick index 0.
        val reversedP7b = encodePkcs7Certificates(listOf(rootCert, leafCert))
        val client = LocalMfiAuthenticationClient.fromBytes(reversedP7b, leafKp.private.encoded)

        assertEquals(3, client.protocolMajor())
        assertArrayEquals(reversedP7b, client.readCertificate(10_000))

        val challenge = ByteArray(32) { (it + 1).toByte() }
        val rawSig = client.signChallenge(challenge)
        assertEquals(64, rawSig.size)

        // Convert raw R||S (64 bytes) back to DER and verify with leaf public key.
        val r = BigInteger(1, rawSig.copyOfRange(0, 32))
        val s = BigInteger(1, rawSig.copyOfRange(32, 64))
        val derSig = DERSequence(arrayOf(ASN1Integer(r), ASN1Integer(s))).encoded
        val verifier = Signature.getInstance("NONEwithECDSA").apply {
            initVerify(leafCert.publicKey)
            update(challenge)
        }
        assertTrue(verifier.verify(derSig))
    }

    private fun generateEcKeyPair(): KeyPair {
        val kpg = KeyPairGenerator.getInstance("EC")
        kpg.initialize(ECGenParameterSpec("secp256r1"))
        return kpg.generateKeyPair()
    }

    private fun buildSelfSignedEcCertificate(
        subjectDn: String,
        keyPair: KeyPair,
        serial: Long
    ): X509Certificate {
        val sigAlg = AlgorithmIdentifier(X9ObjectIdentifiers.ecdsa_with_SHA256)
        val name = X500Name(subjectDn)
        val now = System.currentTimeMillis()
        val tbsGen = V3TBSCertificateGenerator().apply {
            setSerialNumber(ASN1Integer(serial))
            setSignature(sigAlg)
            setIssuer(name)
            setStartDate(Time(Date(now - 60_000L)))
            setEndDate(Time(Date(now + 86_400_000L)))
            setSubject(name)
            setSubjectPublicKeyInfo(SubjectPublicKeyInfo.getInstance(keyPair.public.encoded))
        }
        val tbs = tbsGen.generateTBSCertificate()
        val tbsDer = tbs.encoded
        val signatureBytes = Signature.getInstance("SHA256withECDSA").run {
            initSign(keyPair.private)
            update(tbsDer)
            sign()
        }
        val certSeq = DERSequence(
            ASN1EncodableVector().apply {
                add(tbs)
                add(sigAlg)
                add(DERBitString(signatureBytes))
            }
        ).encoded
        val cf = CertificateFactory.getInstance("X.509")
        return cf.generateCertificate(ByteArrayInputStream(certSeq)) as X509Certificate
    }

    private fun encodePkcs7Certificates(certs: List<X509Certificate>): ByteArray {
        val certSetVec = ASN1EncodableVector()
        certs.forEach { cert ->
            certSetVec.add(org.bouncycastle.asn1.x509.Certificate.getInstance(cert.encoded))
        }
        val certSet: ASN1Set = DERSet(certSetVec)
        val signedData = SignedData(
            ASN1Integer(1),
            DERSet(),
            ContentInfo(PKCSObjectIdentifiers.data, null),
            certSet,
            null,
            DERSet()
        )
        return ContentInfo(PKCSObjectIdentifiers.signedData, signedData).encoded
    }
}
