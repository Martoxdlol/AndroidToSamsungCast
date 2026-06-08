package com.example.screencast

import android.net.Uri
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import java.io.File

data class CastDevice(
    val name: String,
    val ipAddress: String,
    val locationXmlUrl: String,
    val controlUrl: String,
    val serviceType: String = "urn:schemas-upnp-org:service:AVTransport:1"
)

object StreamManager {
    // Flow of compressed JPEGs from ScreenCaptureService
    val frameFlow = MutableSharedFlow<ByteArray>(replay = 1, onBufferOverflow = kotlinx.coroutines.channels.BufferOverflow.DROP_OLDEST)
    
    // Status Trackers
    val isMirroring = MutableStateFlow(false)
    var currentVideoFile: File? = null
    var currentVideoTitle: String = ""
    var currentVideoUri: Uri? = null
    var currentSubtitleUri: Uri? = null
    var currentSubtitleTitle: String = ""
    
    // Remote states
    val isPlaying = MutableStateFlow(false)
    var currentProgressSeconds = 0L
    var videoDurationSeconds = 0L
}
