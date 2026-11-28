package com.tvlink.phone

data class DiscoveredTv(
    val name: String,
    val ip: String,
    val tcpPort: Int = 45891,
    val httpPort: Int = 45892,
    val pinRequired: Boolean = true,
    val accessibilityEnabled: Boolean = false,
    val hasCompanion: Boolean = true,
    val hasNativeRemote: Boolean = false
)

data class TvFileItem(
    val name: String,
    val size: Long,
    val lastModified: Long,
    val mime: String
)

data class TvAppItem(
    val name: String,
    val pkg: String
)

sealed class ConnectionStatus {
    data object Disconnected : ConnectionStatus()
    data class Connecting(val ip: String) : ConnectionStatus()
    data class Connected(
        val tvName: String,
        val ip: String,
        val httpPort: Int,
        val pin: String,
        val accessibilityEnabled: Boolean,
        val imeEnabled: Boolean
    ) : ConnectionStatus()
    data class Error(val message: String) : ConnectionStatus()
}

data class TransferProgress(
    val active: Boolean = false,
    val title: String = "",
    val transferredBytes: Long = 0L,
    val totalBytes: Long = 0L,
    val bytesPerSec: Long = 0L
)
