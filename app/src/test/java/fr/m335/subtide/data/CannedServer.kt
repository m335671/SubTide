package fr.m335.subtide.data

import kotlinx.coroutines.runBlocking
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CompletableFuture

/** Serves one canned HTTP answer on a local port and hands back the raw request it received. */
internal fun <T> withServer(status: String, body: String, call: suspend (rootUrl: String) -> T): Pair<Result<T>, String> =
    ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
        server.soTimeout = 5_000
        val received = CompletableFuture.supplyAsync {
            server.accept().use { socket ->
                val input = socket.getInputStream()
                val request = StringBuilder()
                while (!request.endsWith("\r\n\r\n")) request.append(input.read().toChar())
                val length = Regex("(?i)content-length: (\\d+)").find(request)?.groupValues?.get(1)?.toInt() ?: 0
                repeat(length) { request.append(input.read().toChar()) }
                socket.getOutputStream().write(
                    ("HTTP/1.1 $status\r\nContent-Type: application/json\r\n" +
                        "Content-Length: ${body.length}\r\nConnection: close\r\n\r\n$body").toByteArray(),
                )
                request.toString()
            }
        }
        val result = runCatching { runBlocking { call("http://127.0.0.1:${server.localPort}") } }
        result to received.get()
    }
