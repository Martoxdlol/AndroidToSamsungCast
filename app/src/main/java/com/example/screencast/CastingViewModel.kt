package com.example.screencast

import android.app.Application
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Build
import android.util.Log
import android.widget.Toast
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import java.io.File
import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.Locale

class CastingViewModel(application: Application) : AndroidViewModel(application) {

    private val context = application.applicationContext
    private val httpClient = OkHttpClient.Builder().build()
    private val ssdpDiscovery = SsdpDiscovery(context, httpClient)
    private val soapClient = SoapClient(httpClient)
    private val mediaServer = HttpMediaServer(context, 8080)

    // State flows
    private val _devices = MutableStateFlow<List<CastDevice>>(emptyList())
    val devices = _devices.asStateFlow()

    private val _isScanning = MutableStateFlow(false)
    val isScanning = _isScanning.asStateFlow()

    private val _selectedDevice = MutableStateFlow<CastDevice?>(null)
    val selectedDevice = _selectedDevice.asStateFlow()

    private val _localIp = MutableStateFlow<String?>(null)
    val localIp = _localIp.asStateFlow()

    private val _localVideos = MutableStateFlow<List<VideoItem>>(emptyList())
    val localVideos = _localVideos.asStateFlow()

    private val _activeVideo = MutableStateFlow<VideoItem?>(null)
    val activeVideo = _activeVideo.asStateFlow()

    private val _isTvPlaying = MutableStateFlow(false)
    val isTvPlaying = _isTvPlaying.asStateFlow()

    val isCastScreenActive = StreamManager.isMirroring

    private val _currentProgressSeconds = MutableStateFlow(0L)
    val currentProgressSeconds = _currentProgressSeconds.asStateFlow()

    private val _videoDurationSeconds = MutableStateFlow(0L)
    val videoDurationSeconds = _videoDurationSeconds.asStateFlow()

    private var progressJob: kotlinx.coroutines.Job? = null
    private var consecutivePollFailures = 0

    private fun startProgressPolling() {
        progressJob?.cancel()
        consecutivePollFailures = 0
        progressJob = viewModelScope.launch {
            while (true) {
                delay(2000)
                val device = _selectedDevice.value
                val active = _activeVideo.value
                if (device != null && active != null) {
                    val state = soapClient.getTransportState(device.controlUrl, device.serviceType)
                    if (state != null) {
                        consecutivePollFailures = 0
                        when (state) {
                            "PLAYING" -> {
                                _isTvPlaying.value = true
                                StreamManager.isPlaying.value = true
                            }
                            "PAUSED_PLAYBACK" -> {
                                _isTvPlaying.value = false
                                StreamManager.isPlaying.value = false
                            }
                            "STOPPED" -> {
                                _isTvPlaying.value = false
                                StreamManager.isPlaying.value = false
                                _activeVideo.value = null
                                stopProgressPolling()
                                break
                            }
                        }
                        
                        val info = soapClient.getPositionInfo(device.controlUrl, device.serviceType)
                        if (info != null) {
                            if (info.relTimeSeconds >= 0) {
                                StreamManager.currentProgressSeconds = info.relTimeSeconds
                                _currentProgressSeconds.value = info.relTimeSeconds
                            }
                            if (info.durationSeconds > 0) {
                                StreamManager.videoDurationSeconds = info.durationSeconds
                                _videoDurationSeconds.value = info.durationSeconds
                            }
                        }
                    } else {
                        consecutivePollFailures++
                        if (consecutivePollFailures >= 4) {
                            DebugLogger.log("CastingViewModel", "Lost response from Cast TV. Resetting idle state.", DebugLogger.LogType.WARNING)
                            _isTvPlaying.value = false
                            StreamManager.isPlaying.value = false
                            _activeVideo.value = null
                            stopProgressPolling()
                            break
                        }
                    }
                } else {
                    stopProgressPolling()
                    break
                }
            }
        }
    }

    private fun stopProgressPolling() {
        progressJob?.cancel()
        progressJob = null
    }

    private val _selectedSubtitleName = MutableStateFlow<String?>(null)
    val selectedSubtitleName = _selectedSubtitleName.asStateFlow()

    init {
        _localIp.value = getWifiIpAddress(context)
        DebugLogger.log("CastingViewModel", "CastingViewModel initialized. WiFi IP: ${_localIp.value ?: "Disconnected"}", DebugLogger.LogType.INFO)
        
        // Load persistable picked recents
        _localVideos.value = getRecentVideos()

        // Auto-start dynamic web server
        try {
            mediaServer.start()
            DebugLogger.log("CastingViewModel", "Local streaming HTTP web server started successfully", DebugLogger.LogType.SUCCESS)
        } catch (e: Exception) {
            DebugLogger.log("CastingViewModel", "Failed starting media streaming server: ${e.message}", DebugLogger.LogType.ERROR)
        }

        // Quick Scan on launch
        triggerScan()
    }

    fun triggerScan() {
        if (_isScanning.value) return
        viewModelScope.launch {
            _isScanning.value = true
            DebugLogger.log("CastingViewModel", "Initiating SSDP Smart TV device scan on network...", DebugLogger.LogType.INFO)
            try {
                _devices.value = ssdpDiscovery.discoverDevices()
                DebugLogger.log("CastingViewModel", "SSDP scan completed. Found ${_devices.value.size} DLNA renderer TVs", DebugLogger.LogType.SUCCESS)
            } catch (e: Exception) {
                DebugLogger.log("CastingViewModel", "SSDP hardware discovery call failed: ${e.message}", DebugLogger.LogType.ERROR)
            } finally {
                _isScanning.value = false
            }
        }
    }

    fun selectDevice(device: CastDevice?) {
        _selectedDevice.value = device
        if (device != null) {
            Toast.makeText(context, "Target set to: ${device.name}", Toast.LENGTH_SHORT).show()
            DebugLogger.log("CastingViewModel", "Active cast target updated: ${device.name} (${device.controlUrl})", DebugLogger.LogType.SUCCESS)
        } else {
            DebugLogger.log("CastingViewModel", "Active cast target cleared", DebugLogger.LogType.INFO)
        }
    }

    fun getLocalVideoFiles() {
        // Retrieve recently picked content rather than scanning storage
        _localVideos.value = getRecentVideos()
    }

    fun onVideoFilePicked(uri: Uri) {
        var title = "Picked Video"
        var size = 0L
        var duration = 0L

        try {
            context.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
                val nameIndex = cursor.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
                val sizeIndex = cursor.getColumnIndex(android.provider.OpenableColumns.SIZE)
                if (cursor.moveToFirst()) {
                    if (nameIndex != -1) title = cursor.getString(nameIndex) ?: "Picked Video"
                    if (sizeIndex != -1) size = cursor.getLong(sizeIndex)
                }
            }
        } catch (e: Exception) {
            DebugLogger.log("CastingViewModel", "Failed to query metadata for picked video: ${e.message}", DebugLogger.LogType.WARNING)
        }

        try {
            val retriever = android.media.MediaMetadataRetriever()
            retriever.setDataSource(context, uri)
            val durationStr = retriever.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_DURATION)
            duration = durationStr?.toLongOrNull() ?: 0L
            retriever.release()
        } catch (e: Exception) {
            DebugLogger.log("CastingViewModel", "Failed to retrieve duration using retriever: ${e.message}", DebugLogger.LogType.WARNING)
        }

        saveRecentVideo(title, uri, duration, size)
        
        // Start streaming instantly if a device is connected
        if (_selectedDevice.value != null) {
            val matchedVideo = _localVideos.value.firstOrNull { it.uri.toString() == uri.toString() }
            if (matchedVideo != null) {
                startCastLocalVideo(matchedVideo)
            }
        }
    }

    fun onSubtitleFilePicked(uri: Uri) {
        var name = "Subtitles (.srt)"
        try {
            context.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
                val nameIndex = cursor.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
                if (cursor.moveToFirst() && nameIndex != -1) {
                    name = cursor.getString(nameIndex) ?: "Subtitles (.srt)"
                }
            }
        } catch (e: Exception) {}

        try {
            context.contentResolver.takePersistableUriPermission(
                uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION
            )
        } catch (e: Exception) {}

        StreamManager.currentSubtitleUri = uri
        StreamManager.currentSubtitleTitle = name
        _selectedSubtitleName.value = name
        Toast.makeText(context, "Loaded subtitles: $name", Toast.LENGTH_SHORT).show()
        DebugLogger.log("CastingViewModel", "Manual external subtitles loaded: $name", DebugLogger.LogType.SUCCESS)

        // If currently playing a video, re-broadcast metadata to inject subtitles instantly!
        val active = _activeVideo.value
        if (active != null) {
            DebugLogger.log("CastingViewModel", "Existing stream active. Re-casting to apply subtitles...", DebugLogger.LogType.INFO)
            startCastLocalVideo(active)
        }
    }

    fun clearSubtitles() {
        StreamManager.currentSubtitleUri = null
        StreamManager.currentSubtitleTitle = ""
        _selectedSubtitleName.value = null
        Toast.makeText(context, "Subtitles removed", Toast.LENGTH_SHORT).show()
        DebugLogger.log("CastingViewModel", "External subtitle file cleared", DebugLogger.LogType.INFO)

        val active = _activeVideo.value
        if (active != null) {
            startCastLocalVideo(active)
        }
    }

    private fun getMimeType(title: String): String {
        val lowercaseTitle = title.lowercase()
        return when {
            lowercaseTitle.endsWith(".mkv") -> "video/x-matroska"
            lowercaseTitle.endsWith(".webm") -> "video/webm"
            lowercaseTitle.endsWith(".avi") -> "video/x-msvideo"
            lowercaseTitle.endsWith(".mov") -> "video/quicktime"
            lowercaseTitle.endsWith(".flv") -> "video/x-flv"
            lowercaseTitle.endsWith(".3gp") -> "video/3gpp"
            lowercaseTitle.endsWith(".wmv") -> "video/x-ms-wmv"
            else -> "video/mp4"
        }
    }

    // Video play/pause soap controllers
    fun startCastLocalVideo(video: VideoItem) {
        val device = _selectedDevice.value
        val ip = _localIp.value
        if (device == null) {
            Toast.makeText(context, "Select a TV first to begin casting", Toast.LENGTH_SHORT).show()
            return
        }
        if (ip == null) {
            Toast.makeText(context, "No stable Wi-Fi connection detected", Toast.LENGTH_SHORT).show()
            return
        }

        // Configure server values
        StreamManager.currentVideoFile = if (video.path.isNotEmpty()) File(video.path) else null
        StreamManager.currentVideoUri = video.uri
        StreamManager.currentVideoTitle = video.title
        StreamManager.currentProgressSeconds = 0L
        StreamManager.videoDurationSeconds = video.duration / 1000

        _activeVideo.value = video
        _currentProgressSeconds.value = 0L
        _videoDurationSeconds.value = video.duration / 1000

        val streamUrl = "http://$ip:8080/video"
        val subtitleUrl = if (StreamManager.currentSubtitleUri != null) "http://$ip:8080/subtitles.srt" else null

        viewModelScope.launch {
            Toast.makeText(context, "Initializing video play on ${device.name}...", Toast.LENGTH_SHORT).show()
            val successSet = soapClient.setAVTransportUri(
                device.controlUrl,
                streamUrl,
                video.title,
                device.serviceType,
                subtitleUrl = subtitleUrl,
                mimeType = getMimeType(video.title),
                size = video.size,
                durationMs = video.duration
            )
            if (successSet) {
                delay(400) // slight delay to let TV prepare buffer
                val successPlay = soapClient.play(device.controlUrl, device.serviceType)
                if (successPlay) {
                    _isTvPlaying.value = true
                    StreamManager.isPlaying.value = true
                    startProgressPolling()
                    Toast.makeText(context, "Streaming video now", Toast.LENGTH_SHORT).show()
                } else {
                    _isTvPlaying.value = false
                    StreamManager.isPlaying.value = false
                    _activeVideo.value = null
                    Toast.makeText(context, "Metadata loaded. Click Play on Remote.", Toast.LENGTH_SHORT).show()
                }
            } else {
                _isTvPlaying.value = false
                StreamManager.isPlaying.value = false
                _activeVideo.value = null
                Toast.makeText(context, "Failed to handshake. Retry casting.", Toast.LENGTH_SHORT).show()
            }
        }
    }

    fun startCastCloudVideo(title: String, url: String) {
        val device = _selectedDevice.value
        if (device == null) {
            Toast.makeText(context, "Select a TV first to begin casting", Toast.LENGTH_SHORT).show()
            return
        }

        // Create virtual video placeholder
        StreamManager.currentVideoFile = null
        StreamManager.currentVideoUri = null
        StreamManager.currentVideoTitle = title
        _activeVideo.value = VideoItem(-1, title, url, Uri.parse(url), 600000, 0)
        _currentProgressSeconds.value = 0L
        _videoDurationSeconds.value = 600L

        viewModelScope.launch {
            Toast.makeText(context, "Connecting cloud stream: $title", Toast.LENGTH_SHORT).show()
            val successSet = soapClient.setAVTransportUri(
                device.controlUrl,
                url,
                title,
                device.serviceType,
                subtitleUrl = null,
                mimeType = "video/mp4",
                size = 0L,
                durationMs = 600000L
            )
            if (successSet) {
                delay(400)
                val successPlay = soapClient.play(device.controlUrl, device.serviceType)
                if (successPlay) {
                    _isTvPlaying.value = true
                    StreamManager.isPlaying.value = true
                    startProgressPolling()
                    Toast.makeText(context, "Streaming demo video directly on TV!", Toast.LENGTH_SHORT).show()
                } else {
                    _isTvPlaying.value = false
                    StreamManager.isPlaying.value = false
                    _activeVideo.value = null
                    Toast.makeText(context, "Metadata loaded. Click Play on Remote.", Toast.LENGTH_SHORT).show()
                }
            } else {
                _isTvPlaying.value = false
                StreamManager.isPlaying.value = false
                _activeVideo.value = null
                Toast.makeText(context, "Connection failed. Smart TV rejected the stream URL.", Toast.LENGTH_SHORT).show()
            }
        }
    }

    fun remotePlay() {
        val device = _selectedDevice.value ?: return
        viewModelScope.launch {
            if (soapClient.play(device.controlUrl, device.serviceType)) {
                _isTvPlaying.value = true
                StreamManager.isPlaying.value = true
                startProgressPolling()
            }
        }
    }

    fun remotePause() {
        val device = _selectedDevice.value ?: return
        viewModelScope.launch {
            if (soapClient.pause(device.controlUrl, device.serviceType)) {
                _isTvPlaying.value = false
                StreamManager.isPlaying.value = false
                stopProgressPolling()
            }
        }
    }

    fun remoteStop() {
        val device = _selectedDevice.value ?: return
        viewModelScope.launch {
            if (soapClient.stop(device.controlUrl, device.serviceType)) {
                _isTvPlaying.value = false
                StreamManager.isPlaying.value = false
                _activeVideo.value = null
                stopProgressPolling()
                StreamManager.currentProgressSeconds = 0L
                _currentProgressSeconds.value = 0L
            }
        }
    }

    fun remoteSeek(seconds: Long) {
        val device = _selectedDevice.value ?: return
        viewModelScope.launch {
            if (soapClient.seek(device.controlUrl, seconds, device.serviceType)) {
                StreamManager.currentProgressSeconds = seconds
                _currentProgressSeconds.value = seconds
            }
        }
    }

    // Mirror screen controls
    fun startCastScreenService(resultCode: Int, resultData: Intent) {
        val intent = Intent(context, ScreenCaptureService::class.java).apply {
            putExtra(ScreenCaptureService.EXTRA_RESULT_CODE, resultCode)
            putExtra(ScreenCaptureService.EXTRA_RESULT_DATA, resultData)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            context.startForegroundService(intent)
        } else {
            context.startService(intent)
        }
        DebugLogger.log("CastingViewModel", "Screen mirroring foreground capture service started.", DebugLogger.LogType.SUCCESS)

        // Handshake directly to the selected TV
        val device = _selectedDevice.value
        val ip = _localIp.value
        if (device != null && ip != null) {
            val liveUrl = "http://$ip:8080/live"
            viewModelScope.launch {
                Toast.makeText(context, "Handshaking screen cast with TV...", Toast.LENGTH_SHORT).show()
                val successSet = soapClient.setAVTransportUri(
                    controlUrl = device.controlUrl,
                    streamUrl = liveUrl,
                    title = "Interactive Phone Cast",
                    serviceType = device.serviceType,
                    subtitleUrl = null,
                    mimeType = "video/x-motion-jpeg"
                )
                if (successSet) {
                    delay(400)
                    val successPlay = soapClient.play(device.controlUrl, device.serviceType)
                    if (successPlay) {
                        Toast.makeText(context, "Mirroring screen on TV!", Toast.LENGTH_SHORT).show()
                        DebugLogger.log("CastingViewModel", "Screen mirroring active on TV.", DebugLogger.LogType.SUCCESS)
                    } else {
                        Toast.makeText(context, "TV failed to start projection play.", Toast.LENGTH_SHORT).show()
                        stopCastScreenService()
                    }
                } else {
                    Toast.makeText(context, "TV rejected projection service setup.", Toast.LENGTH_SHORT).show()
                    stopCastScreenService()
                }
            }
        } else {
            Toast.makeText(context, "Mirroring started! View on browser at http://${ip ?: "localhost"}:8080/", Toast.LENGTH_LONG).show()
        }
    }

    fun stopCastScreenService() {
        val device = _selectedDevice.value
        if (device != null) {
            viewModelScope.launch {
                soapClient.stop(device.controlUrl, device.serviceType)
            }
        }
        val intent = Intent(context, ScreenCaptureService::class.java)
        context.stopService(intent)
        Toast.makeText(context, "Screen streaming session stopped", Toast.LENGTH_SHORT).show()
    }

    private fun saveRecentVideo(title: String, uri: Uri, duration: Long, size: Long) {
        try {
            context.contentResolver.takePersistableUriPermission(
                uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION
            )
        } catch (e: Exception) {}

        val prefs = context.getSharedPreferences("swiftcast_prefs", Context.MODE_PRIVATE)
        val list = getRecentVideos().toMutableList()
        list.removeAll { it.uri.toString() == uri.toString() }

        val newItem = VideoItem(
            id = uri.toString().hashCode().toLong(),
            title = title,
            path = "",
            uri = uri,
            duration = duration,
            size = size
        )
        list.add(0, newItem)
        if (list.size > 15) {
            list.removeAt(list.size - 1)
        }

        val serialized = list.joinToString("\n======\n") { item ->
            "${item.title}|||${item.uri}|||${item.duration}|||${item.size}"
        }
        prefs.edit().putString("recent_videos_raw", serialized).apply()
        _localVideos.value = list
    }

    private fun getRecentVideos(): List<VideoItem> {
        val prefs = context.getSharedPreferences("swiftcast_prefs", Context.MODE_PRIVATE)
        val raw = prefs.getString("recent_videos_raw", null) ?: return emptyList()
        val list = mutableListOf<VideoItem>()
        val entries = raw.split("\n======\n")
        for (entry in entries) {
            if (entry.isBlank()) continue
            val parts = entry.split("|||")
            if (parts.size >= 4) {
                val title = parts[0]
                val uriStr = parts[1]
                val duration = parts[2].toLongOrNull() ?: 0L
                val size = parts[3].toLongOrNull() ?: 0L
                list.add(
                    VideoItem(
                        id = uriStr.hashCode().toLong(),
                        title = title,
                        path = "",
                        uri = Uri.parse(uriStr),
                        duration = duration,
                        size = size
                    )
                )
            }
        }
        return list
    }

    fun clearRecentVideos() {
        val prefs = context.getSharedPreferences("swiftcast_prefs", Context.MODE_PRIVATE)
        prefs.edit().remove("recent_videos_raw").apply()
        _localVideos.value = emptyList()
        Toast.makeText(context, "Cleared recently picked videos", Toast.LENGTH_SHORT).show()
    }

    private fun getWifiIpAddress(context: Context): String? {
        val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        val ipAddress = wm.connectionInfo.ipAddress
        if (ipAddress != 0) {
            return String.format(
                Locale.US,
                "%d.%d.%d.%d",
                ipAddress and 0xff,
                ipAddress shr 8 and 0xff,
                ipAddress shr 16 and 0xff,
                ipAddress shr 24 and 0xff
            )
        }
        try {
            val interfaces = NetworkInterface.getNetworkInterfaces()
            while (interfaces.hasMoreElements()) {
                val networkInterface = interfaces.nextElement()
                val addresses = networkInterface.inetAddresses
                while (addresses.hasMoreElements()) {
                    val address = addresses.nextElement()
                    if (!address.isLoopbackAddress && address is Inet4Address) {
                        return address.hostAddress
                    }
                }
            }
        } catch (ex: Exception) {
            ex.printStackTrace()
        }
        return null
    }

    override fun onCleared() {
        super.onCleared()
        mediaServer.stop()
        stopCastScreenService()
        stopProgressPolling()
    }
}
