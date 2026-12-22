package com.example.obdaiscanner

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.util.Collections
import kotlin.concurrent.thread

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class OnDeviceModelStorePartsTest {

    private lateinit var server: ServerSocket
    private lateinit var serverThread: Thread
    private lateinit var store: OnDeviceModelStore
    private val ranges = Collections.synchronizedList(mutableListOf<String?>())
    private val part1 = ByteArray(1_000) { (it % 251).toByte() }
    private val part2 = ByteArray(600) { ((it + 7) % 251).toByte() }
    private val full = part1 + part2

    private val port: Int get() = server.localPort

    @Before
    fun setUp() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        store = OnDeviceModelStore(app)
        server = ServerSocket(0, 5, InetAddress.getByName("127.0.0.1"))
        serverThread = thread(isDaemon = true, name = "test-part-server") {
            while (!server.isClosed) {
                val sock = try {
                    server.accept()
                } catch (e: Exception) {
                    break
                }
                sock.use { s ->
                    val reader = s.getInputStream().bufferedReader(Charsets.ISO_8859_1)
                    val requestLine = reader.readLine() ?: return@use
                    val path = requestLine.split(" ").getOrNull(1).orEmpty()
                    var range: String? = null
                    while (true) {
                        val line = reader.readLine() ?: break
                        if (line.isEmpty()) break
                        if (line.startsWith("Range:", ignoreCase = true)) {
                            range = line.substringAfter(":").trim()
                        }
                    }
                    ranges.add(range)
                    val data = when (path) {
                        "/pocket.part1" -> part1
                        "/pocket.part2" -> part2
                        else -> null
                    }
                    val out = s.getOutputStream()
                    if (data == null) {
                        out.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                    } else if (range != null && range.startsWith("bytes=")) {
                        val (from, to) = range.removePrefix("bytes=").split("-").map { it.toInt() }
                        val slice = data.copyOfRange(from, minOf(to, data.lastIndex) + 1)
                        val head = "HTTP/1.1 206 Partial Content\r\n" +
                            "Content-Range: bytes $from-$to/${data.size}\r\n" +
                            "Content-Length: ${slice.size}\r\nConnection: close\r\n\r\n"
                        out.write(head.toByteArray())
                        out.write(slice)
                    } else {
                        val head = "HTTP/1.1 200 OK\r\nContent-Length: ${data.size}\r\nConnection: close\r\n\r\n"
                        out.write(head.toByteArray())
                        out.write(data)
                    }
                    out.flush()
                }
            }
        }
    }

    @After
    fun tearDown() {
        server.close()
        serverThread.join(2_000)
    }

    @Test
    fun downloadParts_concatenatesPartsInOrder() {
        val part = File(ApplicationProvider.getApplicationContext<Application>().cacheDir, "models_test.part")
        part.delete()
        store.downloadParts(urls(), "", part, spec()) { _, _, _ -> }

        assertThat(part.readBytes()).isEqualTo(full)
    }

    @Test
    fun downloadParts_resumesFromExistingBytesWithRange() {
        val part = File(ApplicationProvider.getApplicationContext<Application>().cacheDir, "models_test_resume.part")
        part.writeBytes(part1.copyOfRange(0, 300))
        store.downloadParts(urls(), "", part, spec()) { _, _, _ -> }

        assertThat(part.readBytes()).isEqualTo(full)
        assertThat(ranges.first()).isEqualTo("bytes=300-999")
        assertThat(ranges.last()).isEqualTo("bytes=0-599")
    }

    private fun urls(): List<String> = listOf(
        "http://127.0.0.1:$port/pocket.part1",
        "http://127.0.0.1:$port/pocket.part2"
    )

    private fun spec(): OnDeviceModelSpec = OnDeviceModelSpec(
        id = "test_parts",
        title = "Test parts",
        fileName = "pocket-test.gguf",
        repo = "owner/repo",
        sizeBytes = full.size.toLong(),
        minRamGb = 1,
        tier = "light",
        preferGpu = false,
        maxTokens = 16,
        description = "",
        githubRepo = "owner/repo",
        githubTag = "models",
        githubAssets = listOf("pocket.part1", "pocket.part2"),
        githubPartBytes = part1.size.toLong()
    )
}
