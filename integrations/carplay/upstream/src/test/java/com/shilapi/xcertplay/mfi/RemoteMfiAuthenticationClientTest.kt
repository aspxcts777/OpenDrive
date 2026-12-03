package com.shilapi.xcertplay.mfi

import com.shilapi.xcertplay.iap2.message.Iap2AuthenticationMessages
import java.io.BufferedInputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Base64
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Before
import org.junit.Test

class RemoteMfiAuthenticationClientTest {
    private data class Request(
        val method: String,
        val path: String,
        val headers: Map<String, String>,
        val body: String,
    )

    private class MiniExchange(val request: Request) {
        var statusCode: Int = 200
        var responseBody: ByteArray = ByteArray(0)

        fun respond(code: Int, body: String) {
            statusCode = code
            responseBody = body.toByteArray(StandardCharsets.UTF_8)
        }
    }

    private lateinit var serverSocket: ServerSocket
    private lateinit var serverExecutor: ExecutorService
    private val routes = ConcurrentHashMap<String, (MiniExchange) -> Unit>()

    @Before
    fun startServer() {
        serverSocket = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
        serverExecutor = Executors.newCachedThreadPool()
        serverExecutor.execute {
            while (!serverSocket.isClosed) {
                val client = try {
                    serverSocket.accept()
                } catch (_: Exception) {
                    break
                }
                serverExecutor.execute {
                    client.use { sock ->
                        val input = BufferedInputStream(sock.getInputStream())
                        val rawHeaders = readHeaderBlock(input) ?: return@execute
                        val lines = rawHeaders.split("\r\n")
                        val requestLine = lines.firstOrNull()?.split(" ") ?: return@execute
                        if (requestLine.size < 2) return@execute
                        val method = requestLine[0]
                        val path = requestLine[1]
                        val headers = LinkedHashMap<String, String>()
                        for (line in lines.drop(1)) {
                            val idx = line.indexOf(':')
                            if (idx > 0) {
                                headers[line.substring(0, idx).trim().lowercase()] =
                                    line.substring(idx + 1).trim()
                            }
                        }
                        val contentLength = headers["content-length"]?.toIntOrNull() ?: 0
                        val bodyBytes = ByteArray(contentLength)
                        var offset = 0
                        while (offset < contentLength) {
                            val n = input.read(bodyBytes, offset, contentLength - offset)
                            if (n <= 0) break
                            offset += n
                        }
                        val exchange = MiniExchange(
                            Request(
                                method = method,
                                path = path,
                                headers = headers,
                                body = String(bodyBytes, 0, offset, StandardCharsets.UTF_8),
                            ),
                        )
                        try {
                            routes[path]?.invoke(exchange) ?: exchange.respond(404, "{}")
                        } catch (t: Throwable) {
                            exchange.respond(500, "{\"detail\":\"${t.message}\"}")
                        }
                        val out = sock.getOutputStream()
                        val header = (
                            "HTTP/1.1 ${exchange.statusCode} OK\r\n" +
                                "Content-Type: application/json\r\n" +
                                "Content-Length: ${exchange.responseBody.size}\r\n" +
                                "Connection: close\r\n\r\n"
                            ).toByteArray(StandardCharsets.US_ASCII)
                        out.write(header)
                        out.write(exchange.responseBody)
                        out.flush()
                    }
                }
            }
        }
    }

    @After
    fun stopServer() {
        runCatching { serverSocket.close() }
        serverExecutor.shutdownNow()
    }

    private fun readHeaderBlock(input: BufferedInputStream): String? {
        val bytes = ArrayList<Byte>(256)
        while (true) {
            val b = input.read()
            if (b < 0) return if (bytes.isEmpty()) null else String(bytes.toByteArray(), StandardCharsets.US_ASCII)
            bytes.add(b.toByte())
            val size = bytes.size
            if (size >= 4 &&
                bytes[size - 4] == '\r'.code.toByte() &&
                bytes[size - 3] == '\n'.code.toByte() &&
                bytes[size - 2] == '\r'.code.toByte() &&
                bytes[size - 1] == '\n'.code.toByte()
            ) {
                return String(bytes.toByteArray(), 0, size - 4, StandardCharsets.US_ASCII)
            }
        }
    }

    @Test
    fun resetsLoadsAndCachesCertificateThenSignsWithStableRequestId() {
        val certificate = ByteArray(300) { it.toByte() }
        val signature = ByteArray(64) { (0xa0 + it).toByte() }
        val certificateRequests = AtomicInteger()
        val signRequests = Collections.synchronizedList(mutableListOf<String>())

        routes["/mfi/reset"] = { exchange ->
            assertEquals("POST", exchange.request.method)
            assertEquals("Bearer test-token", exchange.request.headers["authorization"])
            assertEquals("{}", exchange.request.body)
            exchange.respond(200, "{\"detail\":\"\"}")
        }
        routes["/mfi/certificate"] = { exchange ->
            certificateRequests.incrementAndGet()
            val encoded = Base64.getEncoder().encodeToString(certificate)
            val digest = MessageDigest.getInstance("SHA-256").digest(certificate).toHex()
            exchange.respond(
                200,
                "{\"protocolMajor\":3,\"certificate\":\"$encoded\"," +
                    "\"certificateSha256\":\"$digest\"}",
            )
        }
        routes["/mfi/sign"] = { exchange ->
            val body = exchange.request.body
            signRequests += body
            if (signRequests.size == 1) {
                Thread.sleep(200)
            }
            exchange.respond(
                200,
                "{\"signature\":\"${Base64.getEncoder().encodeToString(signature)}\"}",
            )
        }

        val client = RemoteMfiAuthenticationClient(
            serverAddress = serverAddress(),
            token = "test-token",
            readTimeoutMillis = 50,
        )
        client.reset()
        assertEquals(3, client.protocolMajor())
        assertArrayEquals(certificate, client.readCertificate())
        assertEquals(1, certificateRequests.get())

        val challenge = byteArrayOf(1, 2, 3, 4)
        assertArrayEquals(signature, client.signChallenge(challenge))
        assertEquals(2, signRequests.size)
        val firstRequestId = RemoteMfiJson.string(signRequests[0], "requestId")
        val secondRequestId = RemoteMfiJson.string(signRequests[1], "requestId")
        assertEquals(firstRequestId, secondRequestId)
        assertEquals(
            Base64.getEncoder().encodeToString(challenge),
            RemoteMfiJson.string(signRequests[0], "challenge"),
        )
    }

    @Test
    fun rejectsCertificateWhenSha256DoesNotMatch() {
        routes["/mfi/certificate"] = { exchange ->
            exchange.respond(
                200,
                "{\"protocolMajor\":3,\"certificate\":\"AQID\"," +
                    "\"certificateSha256\":\"${"00".repeat(32)}\"}",
            )
        }

        val error = assertThrows(MfiInvalidDataException::class.java) {
            RemoteMfiAuthenticationClient(serverAddress()).readCertificate()
        }
        assertEquals(
            "Remote certificate SHA-256 does not match certificateSha256",
            error.message,
        )
    }

    @Test
    fun loadsBaaPackageAndBuildsShowcaseIap2Payload() {
        val leaf = ByteArray(40) { (0x10 + it).toByte() }
        val intermediate = ByteArray(60) { (0x80 + it).toByte() }
        val packageBytes = u32(leaf.size) + u32(intermediate.size) + leaf + intermediate

        routes["/mfi/certificate"] = { exchange ->
            val encoded = Base64.getEncoder().encodeToString(packageBytes)
            val digest = MessageDigest.getInstance("SHA-256").digest(packageBytes).toHex()
            exchange.respond(
                200,
                "{\"type\":\"baa\",\"protocolMajor\":3,\"certificate\":\"$encoded\"," +
                    "\"certificateSha256\":\"$digest\"}",
            )
        }

        val client = RemoteMfiAuthenticationClient(serverAddress())
        assertEquals(MfiCertificateType.BAA, client.certificateType)
        assertArrayEquals(
            Iap2AuthenticationMessages.baaCertificatePackage(leaf, intermediate).payload,
            client.readCertificate(),
        )
        val certificates = client.baaCertificates()
        assertArrayEquals(leaf, certificates.leaf)
        assertArrayEquals(intermediate, certificates.intermediate)
    }

    @Test
    fun rejectsUnknownCertificateType() {
        routes["/mfi/certificate"] = { exchange ->
            exchange.respond(
                200,
                "{\"type\":\"unknown\",\"protocolMajor\":3,\"certificate\":\"AQID\"," +
                    "\"certificateSha256\":\"${"00".repeat(32)}\"}",
            )
        }

        val error = assertThrows(MfiInvalidDataException::class.java) {
            RemoteMfiAuthenticationClient(serverAddress()).readCertificate()
        }
        assertEquals("Unsupported remote MFI certificate type 'unknown'", error.message)
    }

    @Test
    fun resetSurfacesHttp500DetailWithoutRetrying() {
        val requests = AtomicInteger()
        routes["/mfi/reset"] = { exchange ->
            requests.incrementAndGet()
            exchange.respond(500, "{\"detail\":\"chip reset failed\"}")
        }

        val error = assertThrows(RemoteMfiHttpException::class.java) {
            RemoteMfiAuthenticationClient(serverAddress()).reset()
        }
        assertEquals(500, error.statusCode)
        assertEquals("chip reset failed", error.detail)
        assertEquals(1, requests.get())
    }

    private fun serverAddress(): String = "http://127.0.0.1:${serverSocket.localPort}"

    private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it.toInt() and 0xff) }

    private fun u32(value: Int): ByteArray = byteArrayOf(
        (value ushr 24).toByte(),
        (value ushr 16).toByte(),
        (value ushr 8).toByte(),
        value.toByte(),
    )
}
