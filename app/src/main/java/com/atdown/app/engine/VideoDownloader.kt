package com.atdown.app.engine

import android.content.ContentValues
import android.content.Context
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.documentfile.provider.DocumentFile
import com.atdown.app.model.VideoItem
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.UUID

object VideoDownloader {

    data class DownloadResult(
        val fileName: String,
        val destinationLabel: String
    )

    suspend fun downloadVideoAsH264Mp4(
        context: Context,
        video: VideoItem,
        maxHeight: Int,
        targetTreeUri: Uri?,
        processId: String,
        onProgress: (Float, String) -> Unit
    ): DownloadResult = withContext(Dispatchers.IO) {
        EngineManager.ensureInitialized(context)

        val workRoot = File(context.getExternalFilesDir(null), "work")
        val jobDir = File(workRoot, UUID.randomUUID().toString()).apply { mkdirs() }

        try {
            onProgress(0f, "Téléchargement avec yt-dlp…")

            val request = YoutubeDLRequest(video.url).apply {
                if (!video.refererUrl.isNullOrBlank() && video.refererUrl != video.url) {
                    addOption("--referer", video.refererUrl)
                }
                addOption("--no-mtime")
                addOption("--no-playlist")
                addOption("--restrict-filenames")
                addOption("-o", "${jobDir.absolutePath}/%(title).80s.%(ext)s")

                if (maxHeight > 0) {
                    addOption(
                        "-f",
                        "bv*[height<=$maxHeight][vcodec~='^(avc|h264)']+ba[acodec^=mp4a]/" +
                            "b[height<=$maxHeight][vcodec~='^(avc|h264)']/" +
                            "bv*[height<=$maxHeight]+ba/b[height<=$maxHeight]/bv*+ba/b"
                    )
                    addOption("-S", "res:$maxHeight,vcodec:h264,acodec:aac,ext:mp4:m4a")
                } else {
                    addOption(
                        "-f",
                        "bv*[vcodec~='^(avc|h264)']+ba[acodec^=mp4a]/" +
                            "b[vcodec~='^(avc|h264)']/bv*+ba/b"
                    )
                    addOption("-S", "vcodec:h264,acodec:aac,ext:mp4:m4a")
                }

                addOption("--merge-output-format", "mp4")
                addOption("--recode-video", "mp4")
                addOption(
                    "--postprocessor-args",
                    "VideoConvertor:-c:v libx264 -preset veryfast -crf 23 -c:a aac -movflags +faststart"
                )
            }

            val callback: (Float, Long, String) -> Unit = { progress, etaSeconds, line ->
                val pct = progress.coerceIn(0f, 100f)
                val statusText = when {
                    line.contains("ffmpeg", ignoreCase = true) ||
                        line.contains("VideoConvertor", ignoreCase = true) ||
                        line.contains("Merger", ignoreCase = true) ->
                        "Traitement FFmpeg (MP4 H.264)…"
                    etaSeconds > 0 ->
                        String.format("Téléchargement : %.1f%% (reste %ds)", pct, etaSeconds)
                    pct > 0f ->
                        String.format("Téléchargement : %.1f%%", pct)
                    else ->
                        "Téléchargement en cours…"
                }
                onProgress(pct, statusText)
            }

            YoutubeDL.getInstance().execute(request, processId, callback)

            var downloadedFile = findLargestMediaFile(jobDir)
                ?: throw IllegalStateException("Aucun fichier vidéo généré par yt-dlp.")

            // Vérification stricte codec H.264 (video/avc) et résolution demandée
            val trackInfo = inspectVideoTrack(downloadedFile)
            val needsFfmpegConvert = !downloadedFile.extension.equals("mp4", ignoreCase = true) ||
                (trackInfo.mime != null && trackInfo.mime != "video/avc") ||
                (maxHeight > 0 && trackInfo.height > maxHeight)

            if (needsFfmpegConvert) {
                onProgress(95f, "Conversion FFmpeg vers MP4 H.264…")
                val converted = File(jobDir, "${downloadedFile.nameWithoutExtension}_h264.mp4")
                val ok = transcodeWithBundledFfmpeg(context, downloadedFile, converted, maxHeight)
                if (ok && converted.exists() && converted.length() > 0L) {
                    downloadedFile.delete()
                    downloadedFile = converted
                }
            }

            onProgress(98f, "Enregistrement dans le dossier choisi…")
            val finalName = ensureMp4Name(downloadedFile.name)
            val destLabel = saveToDestination(context, downloadedFile, finalName, targetTreeUri)

            onProgress(100f, "Terminé !")
            DownloadResult(fileName = finalName, destinationLabel = destLabel)
        } finally {
            jobDir.deleteRecursively()
        }
    }

    private data class TrackInfo(val mime: String?, val height: Int)

    private fun inspectVideoTrack(file: File): TrackInfo {
        val extractor = MediaExtractor()
        return try {
            extractor.setDataSource(file.absolutePath)
            for (i in 0 until extractor.trackCount) {
                val format = extractor.getTrackFormat(i)
                val mime = format.getString(MediaFormat.KEY_MIME)
                if (mime != null && mime.startsWith("video/")) {
                    val height = if (format.containsKey(MediaFormat.KEY_HEIGHT)) {
                        format.getInteger(MediaFormat.KEY_HEIGHT)
                    } else {
                        0
                    }
                    return TrackInfo(mime = mime, height = height)
                }
            }
            TrackInfo(mime = null, height = 0)
        } catch (_: Exception) {
            TrackInfo(mime = null, height = 0)
        } finally {
            runCatching { extractor.release() }
        }
    }

    private fun transcodeWithBundledFfmpeg(
        context: Context,
        input: File,
        output: File,
        maxHeight: Int
    ): Boolean {
        val ffmpegBin = findFfmpegBinary(context) ?: return false
        val libPaths = findLibraryDirectories(context).joinToString(":")

        val cmd = mutableListOf(
            ffmpegBin.absolutePath,
            "-y",
            "-i", input.absolutePath
        )
        if (maxHeight > 0) {
            cmd.add("-vf")
            cmd.add("scale=-2:'min($maxHeight,ih)'")
        }
        cmd.addAll(
            listOf(
                "-c:v", "libx264",
                "-preset", "veryfast",
                "-crf", "23",
                "-c:a", "aac",
                "-movflags", "+faststart",
                output.absolutePath
            )
        )

        val pb = ProcessBuilder(cmd).redirectErrorStream(true)
        if (libPaths.isNotBlank()) {
            pb.environment()["LD_LIBRARY_PATH"] = libPaths
        }
        val process = pb.start()
        process.inputStream.bufferedReader().use { it.readText() }
        return process.waitFor() == 0
    }

    private fun findFfmpegBinary(context: Context): File? {
        val searchRoots = listOfNotNull(
            File(context.noBackupFilesDir, "youtubedl-android"),
            File(context.filesDir, "youtubedl-android"),
            File(context.applicationInfo.nativeLibraryDir)
        )
        for (root in searchRoots) {
            if (!root.exists()) continue
            val match = root.walkTopDown()
                .firstOrNull { file ->
                    file.isFile && (file.name == "ffmpeg" || file.name == "libffmpeg.bin.so" || file.name == "libffmpeg.so")
                }
            if (match != null && (match.canExecute() || match.setExecutable(true))) {
                return match
            }
        }
        return null
    }

    private fun findLibraryDirectories(context: Context): List<String> {
        val dirs = LinkedHashSet<String>()
        dirs.add(context.applicationInfo.nativeLibraryDir)
        val noBackup = File(context.noBackupFilesDir, "youtubedl-android")
        if (noBackup.exists()) {
            noBackup.walkTopDown()
                .filter { it.isDirectory && it.name == "lib" }
                .forEach { dirs.add(it.absolutePath) }
        }
        return dirs.toList()
    }

    private fun findLargestMediaFile(dir: File): File? {
        return dir.listFiles()
            ?.filter { it.isFile && !it.name.endsWith(".part") && !it.name.endsWith(".ytdl") }
            ?.maxByOrNull { it.length() }
    }

    private fun ensureMp4Name(rawName: String): String {
        val base = rawName.substringBeforeLast('.')
            .replace(Regex("""[^\w\-.() ]+"""), "_")
            .trim()
            .ifBlank { "video_${System.currentTimeMillis()}" }
        return "$base.mp4"
    }

    private fun saveToDestination(
        context: Context,
        sourceFile: File,
        fileName: String,
        targetTreeUri: Uri?
    ): String {
        if (targetTreeUri != null) {
            val tree = DocumentFile.fromTreeUri(context, targetTreeUri)
                ?: throw IllegalStateException("Dossier de destination inaccessible.")
            val targetDoc = tree.createFile("video/mp4", fileName)
                ?: throw IllegalStateException("Impossible de créer le fichier dans ce dossier.")
            context.contentResolver.openOutputStream(targetDoc.uri)?.use { out ->
                FileInputStream(sourceFile).use { input -> input.copyTo(out) }
            } ?: throw IllegalStateException("Impossible d'ouvrir le flux de sortie.")
            return tree.name ?: "Dossier personnalisé"
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, fileName)
                put(MediaStore.Downloads.MIME_TYPE, "video/mp4")
                put(
                    MediaStore.Downloads.RELATIVE_PATH,
                    "${Environment.DIRECTORY_DOWNLOADS}/AtDown"
                )
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val resolver = context.contentResolver
            val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: throw IllegalStateException("Erreur MediaStore lors de l'enregistrement.")
            resolver.openOutputStream(uri)?.use { out ->
                FileInputStream(sourceFile).use { input -> input.copyTo(out) }
            } ?: throw IllegalStateException("Impossible d'écrire dans Téléchargements/AtDown.")
            values.clear()
            values.put(MediaStore.Downloads.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
            return "Téléchargements/AtDown"
        } else {
            @Suppress("DEPRECATION")
            val downloadsDir = File(
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                "AtDown"
            ).apply { mkdirs() }
            var target = File(downloadsDir, fileName)
            if (target.exists()) {
                val base = fileName.substringBeforeLast('.')
                target = File(downloadsDir, "${base}_${System.currentTimeMillis()}.mp4")
            }
            FileInputStream(sourceFile).use { input ->
                FileOutputStream(target).use { out -> input.copyTo(out) }
            }
            return target.parentFile?.absolutePath ?: "Download/AtDown"
        }
    }
}
