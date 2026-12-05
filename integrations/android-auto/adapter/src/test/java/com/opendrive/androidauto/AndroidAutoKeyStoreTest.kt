package com.opendrive.androidauto

import org.bouncycastle.openssl.jcajce.JcaPEMWriter
import org.bouncycastle.openssl.jcajce.JcaPKCS8Generator
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.StringWriter
import java.security.KeyPairGenerator

class AndroidAutoKeyStoreTest {

    @Test
    fun parseFlexiblePrivateKeyHandlesPkcs8AndPkcs1Pem() {
        val kpg = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }
        val pair = kpg.generateKeyPair()

        // PKCS#8 PEM ("BEGIN PRIVATE KEY")
        val pkcs8Pem = StringWriter().apply {
            JcaPEMWriter(this).use { it.writeObject(JcaPKCS8Generator(pair.private, null)) }
        }.toString()
        val parsedPkcs8 = AndroidAutoKeyStore.parseFlexiblePrivateKey(pkcs8Pem.toByteArray(Charsets.UTF_8))
        assertEquals("RSA", parsedPkcs8.algorithm)

        // Traditional PKCS#1 PEM ("BEGIN RSA PRIVATE KEY")
        val pkcs1Pem = StringWriter().apply {
            JcaPEMWriter(this).use { it.writeObject(pair.private) }
        }.toString()
        val parsedPkcs1 = AndroidAutoKeyStore.parseFlexiblePrivateKey(pkcs1Pem.toByteArray(Charsets.UTF_8))
        assertEquals("RSA", parsedPkcs1.algorithm)
        assertEquals(parsedPkcs8, parsedPkcs1)
    }
}
