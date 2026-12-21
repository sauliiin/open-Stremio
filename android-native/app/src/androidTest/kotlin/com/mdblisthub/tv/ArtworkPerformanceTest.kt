package com.mdblisthub.tv

import android.graphics.Bitmap
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.system.measureTimeMillis

@RunWith(AndroidJUnit4::class)
class ArtworkPerformanceTest {
    @Test
    fun compareArtworkColdAndWarm(): Unit = runBlocking {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as HubApplication
        ArtworkServer().use { server ->
            repeat(5) { run ->
                val order = if (run % 2 == 0) listOf(4, 12) else listOf(12, 4)
                for (parallel in order) {
                    val urls = List(24) { server.url("run-$run-limit-$parallel-art-$it.jpg") }
                    val before = server.requests.get()
                    val cold = measureTimeMillis {
                        if (parallel == 4) app.warmArtwork(urls, limit = 4) else app.graph.imageWarmer.warm(urls)
                    }
                    assertEquals(24, server.requests.get() - before)
                    val warm = measureTimeMillis {
                        if (parallel == 4) app.warmArtwork(urls, limit = 4) else app.graph.imageWarmer.warm(urls)
                    }
                    assertEquals(24, server.requests.get() - before)
                    Log.i("OmniBenchmark", "artwork run=$run permits=$parallel cold_ms=$cold warm_ms=$warm")
                }
            }
        }
    }
}

private class ArtworkServer : AutoCloseable {
    private val server = ServerSocket(0, 32, InetAddress.getByName("127.0.0.1"))
    private val executor = Executors.newFixedThreadPool(24)
    private val image = ByteArrayOutputStream().use { out ->
        val bitmap = Bitmap.createBitmap(960, 540, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(android.graphics.Color.DKGRAY)
        bitmap.compress(Bitmap.CompressFormat.JPEG, 90, out)
        bitmap.recycle()
        out.toByteArray()
    }

    val requests = AtomicInteger()
    private val listener = thread(name = "artwork-test-server", isDaemon = true) {
        while (!server.isClosed) {
            val connection = runCatching { server.accept() }.getOrNull() ?: break
            executor.execute {
                connection.use { socket ->
                    socket.soTimeout = 5_000
                    val input = socket.getInputStream().bufferedReader()
                    while (!input.readLine().isNullOrBlank()) Unit
                    requests.incrementAndGet()
                    Thread.sleep(240)
                    val output = socket.getOutputStream()
                    output.write(
                        ("HTTP/1.1 200 OK\r\nConnection: close\r\nContent-Type: image/jpeg\r\n" +
                            "Content-Length: ${image.size}\r\nCache-Control: max-age=3600\r\n\r\n").toByteArray(),
                    )
                    output.write(image)
                    output.flush()
                }
            }
        }
    }

    fun url(path: String) = "http://127.0.0.1:${server.localPort}/$path"

    override fun close() {
        server.close()
        listener.join(1_000)
        executor.shutdownNow()
    }
}
