package com.atdown.app.model

data class VideoItem(
    val id: String,
    val title: String,
    val url: String,
    val refererUrl: String?,
    val durationSeconds: Long,
    val sourceHost: String
) {
    fun formattedDuration(): String {
        if (durationSeconds <= 0L) return "Durée inconnue"
        val hours = durationSeconds / 3600
        val minutes = (durationSeconds % 3600) / 60
        val seconds = durationSeconds % 60
        return if (hours > 0) {
            String.format("%d:%02d:%02d", hours, minutes, seconds)
        } else {
            String.format("%02d:%02d", minutes, seconds)
        }
    }
}
