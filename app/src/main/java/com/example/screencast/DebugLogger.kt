package com.example.screencast

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object DebugLogger {
    data class LogEntry(
        val timestamp: String,
        val tag: String,
        val message: String,
        val type: LogType
    )

    enum class LogType {
        INFO, SUCCESS, ERROR, WARNING
    }

    private val _logs = MutableStateFlow<List<LogEntry>>(emptyList())
    val logs = _logs.asStateFlow()

    fun log(tag: String, message: String, type: LogType = LogType.INFO) {
        val sdf = SimpleDateFormat("HH:mm:ss.SSS", Locale.getDefault())
        val entry = LogEntry(sdf.format(Date()), tag, message, type)
        val currentList = _logs.value.toMutableList()
        currentList.add(entry)
        if (currentList.size > 150) {
            currentList.removeAt(0)
        }
        _logs.value = currentList
        android.util.Log.d(tag, "[$type] $message")
    }

    fun clear() {
        _logs.value = emptyList()
    }
}
