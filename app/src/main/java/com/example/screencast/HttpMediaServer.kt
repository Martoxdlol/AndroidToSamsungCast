package com.example.screencast

import android.content.Context
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStream
import java.net.ServerSocket
import java.net.Socket

class HttpMediaServer(private val context: Context, private val port: Int) {
    private var serverSocket: ServerSocket? = null
    private var isRunning = false
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    fun start() {
        if (isRunning) return
        isRunning = true
        scope.launch {
            try {
                serverSocket = ServerSocket(port)
                Log.d("HttpMediaServer", "Local cast server started on port $port")
                while (isRunning) {
                    val socket = serverSocket?.accept() ?: break
                    scope.launch(Dispatchers.IO) {
                        try {
                            handleClient(socket)
                        } catch (e: Exception) {
                            Log.e("HttpMediaServer", "Error handing client: ${e.message}")
                        }
                    }
                }
            } catch (e: Exception) {
                Log.e("HttpMediaServer", "Server socket error: ${e.message}")
            }
        }
    }

    fun stop() {
        isRunning = false
        try {
            serverSocket?.close()
        } catch (e: Exception) {}
        serverSocket = null
    }

    private fun handleClient(socket: Socket) {
        socket.use { s ->
            val reader = BufferedReader(InputStreamReader(s.getInputStream()))
            val headerLine = reader.readLine() ?: return
            val parts = headerLine.split(" ")
            if (parts.size < 2) return
            val method = parts[0]
            val path = parts[1]

            // Read range header if present in request headers
            var rangeHeader: String? = null
            var line: String?
            while (reader.readLine().also { line = it } != null && line!!.isNotEmpty()) {
                if (line!!.startsWith("Range:", ignoreCase = true)) {
                    rangeHeader = line!!.substring(6).trim()
                }
            }

            DebugLogger.log("HttpMediaServer", "Incoming $method request for $path", DebugLogger.LogType.INFO)

            val output = s.getOutputStream()
            when {
                path.startsWith("/video") -> {
                    serveVideo(output, method, rangeHeader)
                }
                path.startsWith("/live") -> {
                    serveMirrorStream(output)
                }
                path.startsWith("/frame") -> {
                    serveSingleFrame(output)
                }
                path.startsWith("/subtitles.srt") -> {
                    serveSubtitles(output)
                }
                else -> {
                    serveHtmlViewer(output)
                }
            }
        }
    }

    private fun serveSubtitles(output: OutputStream) {
        val uri = StreamManager.currentSubtitleUri
        if (uri == null) {
            DebugLogger.log("HttpMediaServer", "Subtitle request failed: currentSubtitleUri is null", DebugLogger.LogType.WARNING)
            val response = "HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\n\r\n"
            output.write(response.toByteArray())
            return
        }
        try {
            context.contentResolver.openInputStream(uri)?.use { stream ->
                val bytes = stream.readBytes()
                val header = "HTTP/1.1 200 OK\r\n" +
                        "Content-Type: text/plain; charset=utf-8\r\n" +
                        "Content-Length: ${bytes.size}\r\n" +
                        "Connection: close\r\n\r\n"
                output.write(header.toByteArray())
                output.write(bytes)
                output.flush()
                DebugLogger.log("HttpMediaServer", "Served subtitles file successfully (${bytes.size} bytes)", DebugLogger.LogType.SUCCESS)
            } ?: run {
                val response = "HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\n\r\n"
                output.write(response.toByteArray())
            }
        } catch (e: Exception) {
            DebugLogger.log("HttpMediaServer", "Error serving subtitle file: ${e.message}", DebugLogger.LogType.ERROR)
            val response = "HTTP/1.1 500 Internal Server Error\r\nContent-Length: 0\r\n\r\n"
            try { output.write(response.toByteArray()) } catch (ex: Exception) {}
        }
    }

    private fun getStreamMimeType(): String {
        val title = StreamManager.currentVideoTitle.lowercase()
        return when {
            title.endsWith(".mkv") || title.endsWith(".webm") || title.endsWith(".mov") || title.endsWith(".mp4") -> {
                "video/mp4" // Always serve popular local codecs as video/mp4 for 100% smart TV compatibility
            }
            title.endsWith(".avi") -> "video/x-msvideo"
            title.endsWith(".3gp") -> "video/3gpp"
            title.endsWith(".wmv") -> "video/x-ms-wmv"
            else -> "video/mp4"
        }
    }

    private fun serveVideo(output: OutputStream, method: String, rangeHeader: String?) {
        val file = StreamManager.currentVideoFile
        val uri = StreamManager.currentVideoUri

        if (uri == null && (file == null || !file.exists())) {
            DebugLogger.log("HttpMediaServer", "Failed to stream video: no active file or Uri", DebugLogger.LogType.ERROR)
            val response = "HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\n\r\n"
            output.write(response.toByteArray())
            return
        }

        var size = 0L
        if (uri != null) {
            try {
                context.contentResolver.openFileDescriptor(uri, "r")?.use { pfd ->
                    size = pfd.statSize
                }
            } catch (e: Exception) {
                DebugLogger.log("HttpMediaServer", "Failed reading Uri file descriptor size: ${e.message}", DebugLogger.LogType.ERROR)
            }
        } else if (file != null) {
            size = file.length()
        }

        if (size <= 0L) {
            DebugLogger.log("HttpMediaServer", "Video stream size is invalid (0 or negative)", DebugLogger.LogType.ERROR)
            val response = "HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\n\r\n"
            output.write(response.toByteArray())
            return
        }

        val detectedMime = getStreamMimeType()
        var start = 0L
        var end = size - 1
        val isRange = rangeHeader != null && rangeHeader.startsWith("bytes=")

        if (isRange) {
            val rangeParts = rangeHeader!!.substring(6).split("-")
            try {
                if (rangeParts[0].isNotEmpty()) {
                    start = rangeParts[0].toLong()
                }
                if (rangeParts.size > 1 && rangeParts[1].isNotEmpty()) {
                    val endVal = rangeParts[1]
                    if (endVal.isNotEmpty()) {
                        end = endVal.toLong()
                    }
                }
            } catch (e: Exception) {}
        }

        val chunkLength = end - start + 1
        val header = if (isRange) {
            "HTTP/1.1 206 Partial Content\r\n" +
                    "Content-Type: $detectedMime\r\n" +
                    "Content-Length: $chunkLength\r\n" +
                    "Content-Range: bytes $start-$end/$size\r\n" +
                    "Accept-Ranges: bytes\r\n" +
                    "contentFeatures.dlna.org: DLNA.ORG_OP=11;DLNA.ORG_CI=0;DLNA.ORG_FLAGS=01700000000000000000000000000000\r\n" +
                    "transferMode.dlna.org: Streaming\r\n" +
                    "Connection: keep-alive\r\n\r\n"
        } else {
            "HTTP/1.1 200 OK\r\n" +
                    "Content-Type: $detectedMime\r\n" +
                    "Content-Length: $size\r\n" +
                    "Accept-Ranges: bytes\r\n" +
                    "contentFeatures.dlna.org: DLNA.ORG_OP=11;DLNA.ORG_CI=0;DLNA.ORG_FLAGS=01700000000000000000000000000000\r\n" +
                    "transferMode.dlna.org: Streaming\r\n" +
                    "Connection: keep-alive\r\n\r\n"
        }

        DebugLogger.log("HttpMediaServer", "Serving $detectedMime. Bytes $start-$end / $size (chunk: $chunkLength)", DebugLogger.LogType.INFO)

        try {
            output.write(header.toByteArray())
            output.flush()
        } catch (e: Exception) {
            return
        }

        if (method.equals("HEAD", ignoreCase = true)) {
            return
        }

        val buffer = ByteArray(64 * 1024)
        var streamToWriteFrom: java.io.InputStream? = null
        try {
            if (uri != null) {
                val pfd = context.contentResolver.openFileDescriptor(uri, "r")
                if (pfd != null) {
                    streamToWriteFrom = android.os.ParcelFileDescriptor.AutoCloseInputStream(pfd)
                }
            } else if (file != null) {
                streamToWriteFrom = java.io.FileInputStream(file)
            }

            streamToWriteFrom?.use { stream ->
                // High speed zero-overhead seek using native FileChannel
                if (stream is java.io.FileInputStream) {
                    try {
                        stream.channel.position(start)
                    } catch (e: Exception) {
                        // If file channel seek fails, fallback to stream skip
                        var skippedBytes = 0L
                        while (skippedBytes < start) {
                            val skipped = stream.skip(start - skippedBytes)
                            if (skipped <= 0) {
                                val read = stream.read(buffer, 0, minOf(buffer.size.toLong(), start - skippedBytes).toInt())
                                if (read == -1) break
                                skippedBytes += read
                            } else {
                                skippedBytes += skipped
                            }
                        }
                    }
                } else {
                    var skippedBytes = 0L
                    while (skippedBytes < start) {
                        val skipped = stream.skip(start - skippedBytes)
                        if (skipped <= 0) {
                            val read = stream.read(buffer, 0, minOf(buffer.size.toLong(), start - skippedBytes).toInt())
                            if (read == -1) break
                            skippedBytes += read
                        } else {
                            skippedBytes += skipped
                        }
                    }
                }

                var remaining = chunkLength
                while (remaining > 0 && isRunning) {
                    val read = stream.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
                    if (read == -1) break
                    output.write(buffer, 0, read)
                    output.flush()
                    remaining -= read
                }
            }
        } catch (e: Exception) {
            Log.d("HttpMediaServer", "Client closed connection or aborted reading stream: ${e.message}")
        }
    }

    private fun serveMirrorStream(output: OutputStream) {
        val header = "HTTP/1.1 200 OK\r\n" +
                "Content-Type: multipart/x-mixed-replace; boundary=--frame\r\n" +
                "Connection: keep-alive\r\n" +
                "Cache-Control: no-cache, no-store, must-revalidate\r\n" +
                "Pragma: no-cache\r\n" +
                "Expires: 0\r\n\r\n"
        output.write(header.toByteArray())
        output.flush()

        val job = scope.launch(Dispatchers.IO) {
            try {
                StreamManager.frameFlow.collect { frameBytes ->
                    val frameHeader = "--frame\r\n" +
                            "Content-Type: image/jpeg\r\n" +
                            "Content-Length: ${frameBytes.size}\r\n\r\n"
                    output.write(frameHeader.toByteArray())
                    output.write(frameBytes)
                    output.write("\r\n".toByteArray())
                    output.flush()
                }
            } catch (e: Exception) {
                // Connection closed or cancelled
            }
        }

        // Wait to keep stream open
        while (isRunning && !job.isCompleted) {
            try {
                Thread.sleep(250)
            } catch (e: InterruptedException) {
                break
            }
        }
        job.cancel()
    }

    private fun serveSingleFrame(output: OutputStream) {
        val frameBytes = StreamManager.frameFlow.replayCache.firstOrNull()
        if (frameBytes == null) {
            val response = "HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\n\r\n"
            try { output.write(response.toByteArray()) } catch (e: Exception) {}
            return
        }
        val header = "HTTP/1.1 200 OK\r\n" +
                "Content-Type: image/jpeg\r\n" +
                "Content-Length: ${frameBytes.size}\r\n" +
                "Cache-Control: no-cache, no-store, must-revalidate\r\n" +
                "Connection: close\r\n\r\n"
        try {
            output.write(header.toByteArray())
            output.write(frameBytes)
            output.flush()
        } catch (e: Exception) {}
    }

    private fun serveHtmlViewer(output: OutputStream) {
        val html = """
            <!DOCTYPE html>
            <html>
            <head>
                <meta name="viewport" content="width=device-width, initial-scale=1.0">
                <title>SwiftCast Viewer</title>
                <style>
                    body {
                        margin: 0;
                        padding: 0;
                        background-color: #0C0D10;
                        color: #ffffff;
                        font-family: -apple-system, BlinkMacSystemFont, "Segoe UI", Roboto, Helvetica, Arial, sans-serif;
                        display: flex;
                        flex-direction: column;
                        align-items: center;
                        justify-content: center;
                        height: 100vh;
                        overflow: hidden;
                    }
                    .stream-container {
                        position: relative;
                        width: 100%;
                        height: 100%;
                        display: flex;
                        align-items: center;
                        justify-content: center;
                    }
                    img {
                        max-width: 100%;
                        max-height: 100%;
                        object-fit: contain;
                    }
                    .badge {
                        position: absolute;
                        bottom: 24px;
                        right: 24px;
                        background: rgba(0, 242, 254, 0.15);
                        border: 1px solid #00F2FE;
                        color: #00F2FE;
                        padding: 8px 18px;
                        border-radius: 40px;
                        font-family: monospace;
                        font-size: 14px;
                        font-weight: bold;
                        box-shadow: 0 0 15px rgba(0, 242, 254, 0.4);
                        letter-spacing: 1px;
                        z-index: 10;
                    }
                </style>
            </head>
            <body>
                <div class="stream-container">
                    <img id="stream-img" src="/frame" alt="SwiftCast Screen Stream">
                    <div class="badge">SWIFTCAST LIVE</div>
                </div>
                <script>
                    var img = document.getElementById('stream-img');
                    var active = true;
                    
                    function updateFrame() {
                        if (!active) return;
                        var nextImg = new Image();
                        nextImg.onload = function() {
                            img.src = this.src;
                            // Polling frequency adapted for ultimate speed and low CPU usage
                            setTimeout(updateFrame, 50);
                        };
                        nextImg.onerror = function() {
                            setTimeout(updateFrame, 200);
                        };
                        nextImg.src = '/frame?t=' + Date.now();
                    }
                    
                    // Fire the loop immediately on system start
                    img.onload = function() {
                        img.onload = null; // Unbind first load triggers
                        setTimeout(updateFrame, 50);
                    };
                    
                    // Fallback to trigger looping if needed
                    setTimeout(updateFrame, 1000);
                </script>
            </body>
            </html>
        """.trimIndent()

        val header = "HTTP/1.1 200 OK\r\n" +
                "Content-Type: text/html\r\n" +
                "Content-Length: ${html.toByteArray().size}\r\n" +
                "Connection: close\r\n\r\n"
        output.write(header.toByteArray())
        output.write(html.toByteArray())
        output.flush()
    }
}
