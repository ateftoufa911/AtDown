package com.atdown.app

import android.Manifest
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.documentfile.provider.DocumentFile
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import com.atdown.app.databinding.ActivityMainBinding
import com.atdown.app.databinding.DialogDownloadOptionsBinding
import com.atdown.app.engine.EngineManager
import com.atdown.app.engine.VideoAnalyzer
import com.atdown.app.engine.VideoDownloader
import com.atdown.app.model.VideoItem
import com.atdown.app.ui.VideoAdapter
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.yausername.youtubedl_android.YoutubeDL
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import java.util.UUID

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var videoAdapter: VideoAdapter

    private var analyzeJob: Job? = null
    private var downloadJob: Job? = null
    private var currentProcessId: String? = null

    private var selectedFolderUri: Uri? = null
    private var dialogBindingRef: DialogDownloadOptionsBinding? = null
    private var pendingLegacyDownload: (() -> Unit)? = null

    private val prefs by lazy { getSharedPreferences("atdown_prefs", Context.MODE_PRIVATE) }

    private val folderPickerLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
            if (uri != null) {
                runCatching {
                    contentResolver.takePersistableUriPermission(
                        uri,
                        Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                    )
                }
                selectedFolderUri = uri
                prefs.edit().putString(KEY_FOLDER_URI, uri.toString()).apply()
                dialogBindingRef?.tvSelectedFolder?.text = describeFolderUri(uri)
            }
        }

    private val storagePermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) {
                pendingLegacyDownload?.invoke()
            } else {
                Toast.makeText(
                    this,
                    "Permission de stockage refusée. Choisissez un dossier personnalisé.",
                    Toast.LENGTH_LONG
                ).show()
            }
            pendingLegacyDownload = null
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        selectedFolderUri = prefs.getString(KEY_FOLDER_URI, null)?.let { Uri.parse(it) }

        setupRecyclerView()
        setupListeners()
        handleIncomingIntent(intent)

        lifecycleScope.launch {
            binding.tvStatus.text = "Initialisation de yt-dlp et FFmpeg…"
            runCatching { EngineManager.ensureInitialized(this@MainActivity) }
                .onSuccess {
                    binding.tvStatus.text = getString(R.string.status_ready)
                }
                .onFailure { err ->
                    binding.tvStatus.text = "Erreur d'initialisation : ${err.localizedMessage}"
                }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIncomingIntent(intent)
    }

    private fun handleIncomingIntent(intent: Intent?) {
        if (intent?.action == Intent.ACTION_SEND && intent.type == "text/plain") {
            val shared = intent.getStringExtra(Intent.EXTRA_TEXT).orEmpty().trim()
            if (shared.isNotBlank()) {
                binding.etUrl.setText(shared)
            }
        }
    }

    private fun setupRecyclerView() {
        videoAdapter = VideoAdapter { video ->
            showDownloadOptionsDialog(video)
        }
        binding.rvVideos.apply {
            layoutManager = LinearLayoutManager(this@MainActivity)
            adapter = videoAdapter
        }
    }

    private fun setupListeners() {
        binding.btnPaste.setOnClickListener {
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            val text = clipboard.primaryClip?.getItemAt(0)?.coerceToText(this)?.toString().orEmpty()
            if (text.isNotBlank()) {
                binding.etUrl.setText(text.trim())
            } else {
                Toast.makeText(this, "Presse-papiers vide", Toast.LENGTH_SHORT).show()
            }
        }

        binding.btnUpdate.setOnClickListener {
            binding.btnUpdate.isEnabled = false
            binding.tvStatus.text = "Mise à jour de yt-dlp…"
            lifecycleScope.launch {
                runCatching { EngineManager.updateYtDlp(this@MainActivity) }
                    .onSuccess { msg ->
                        binding.tvStatus.text = msg
                        Toast.makeText(this@MainActivity, msg, Toast.LENGTH_SHORT).show()
                    }
                    .onFailure { err ->
                        binding.tvStatus.text = "Échec MàJ : ${err.localizedMessage}"
                    }
                binding.btnUpdate.isEnabled = true
            }
        }

        binding.btnAnalyze.setOnClickListener {
            startAnalysis()
        }

        binding.etUrl.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEARCH) {
                startAnalysis()
                true
            } else {
                false
            }
        }

        binding.btnCancelDownload.setOnClickListener {
            currentProcessId?.let { id ->
                runCatching { YoutubeDL.getInstance().destroyProcessById(id) }
            }
            downloadJob?.cancel()
            binding.cardDownloadProgress.visibility = View.GONE
            binding.tvStatus.text = "Téléchargement annulé."
        }
    }

    private fun startAnalysis() {
        val rawUrl = binding.etUrl.text?.toString()?.trim().orEmpty()
        if (rawUrl.isBlank()) {
            binding.tilUrl.error = "Veuillez coller une URL"
            return
        }
        binding.tilUrl.error = null

        analyzeJob?.cancel()
        binding.btnAnalyze.isEnabled = false
        binding.pbAnalyze.visibility = View.VISIBLE
        binding.tvStatus.text = "Analyse en cours…"

        analyzeJob = lifecycleScope.launch {
            try {
                val videos = VideoAnalyzer.analyzePage(this@MainActivity, rawUrl) { msg ->
                    runOnUiThread { binding.tvStatus.text = msg }
                }
                videoAdapter.submitList(videos)
                binding.tvResultsHeader.text = "Vidéos détectées (${videos.size})"
                binding.tvEmpty.visibility = if (videos.isEmpty()) View.VISIBLE else View.GONE
                binding.tvEmpty.text = if (videos.isEmpty()) {
                    "Aucune vidéo trouvée sur cette page."
                } else {
                    ""
                }
                binding.tvStatus.text = if (videos.isEmpty()) {
                    "Analyse terminée : aucune vidéo détectée."
                } else {
                    "Analyse terminée : ${videos.size} vidéo(s) trouvée(s)."
                }
            } catch (_: CancellationException) {
                binding.tvStatus.text = "Analyse annulée."
            } catch (e: Exception) {
                binding.tvStatus.text = "Erreur lors de l'analyse : ${e.localizedMessage}"
            } finally {
                binding.pbAnalyze.visibility = View.GONE
                binding.btnAnalyze.isEnabled = true
            }
        }
    }

    private fun showDownloadOptionsDialog(video: VideoItem) {
        if (downloadJob?.isActive == true) {
            Toast.makeText(this, "Un téléchargement est déjà en cours.", Toast.LENGTH_SHORT).show()
            return
        }

        val dlgBinding = DialogDownloadOptionsBinding.inflate(layoutInflater)
        dialogBindingRef = dlgBinding

        dlgBinding.tvDialogVideoTitle.text = "${video.title} (${video.formattedDuration()})"
        dlgBinding.tvSelectedFolder.text = describeFolderUri(selectedFolderUri)

        dlgBinding.btnChooseFolder.setOnClickListener {
            folderPickerLauncher.launch(selectedFolderUri)
        }

        dlgBinding.btnResetFolder.setOnClickListener {
            selectedFolderUri = null
            prefs.edit().remove(KEY_FOLDER_URI).apply()
            dlgBinding.tvSelectedFolder.text = describeFolderUri(null)
        }

        MaterialAlertDialogBuilder(this)
            .setTitle("Options de téléchargement")
            .setView(dlgBinding.root)
            .setNegativeButton("Annuler") { _, _ ->
                dialogBindingRef = null
            }
            .setPositiveButton("Télécharger") { _, _ ->
                val maxHeight = when (dlgBinding.rgResolution.checkedRadioButtonId) {
                    R.id.rb1080 -> 1080
                    R.id.rb720 -> 720
                    R.id.rb480 -> 480
                    R.id.rb360 -> 360
                    else -> 0
                }
                val chosenUri = selectedFolderUri
                dialogBindingRef = null

                if (chosenUri == null && Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
                    val granted = ContextCompat.checkSelfPermission(
                        this,
                        Manifest.permission.WRITE_EXTERNAL_STORAGE
                    ) == PackageManager.PERMISSION_GRANTED
                    if (!granted) {
                        pendingLegacyDownload = { startDownload(video, maxHeight, null) }
                        storagePermissionLauncher.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
                        return@setPositiveButton
                    }
                }
                startDownload(video, maxHeight, chosenUri)
            }
            .setOnDismissListener {
                dialogBindingRef = null
            }
            .show()
    }

    private fun startDownload(video: VideoItem, maxHeight: Int, targetTreeUri: Uri?) {
        val processId = "dl_${UUID.randomUUID()}"
        currentProcessId = processId

        binding.cardDownloadProgress.visibility = View.VISIBLE
        binding.tvDownloadTitle.text = video.title
        binding.pbDownload.progress = 0
        binding.pbDownload.isIndeterminate = true
        binding.tvDownloadStatus.text = "Préparation…"

        downloadJob = lifecycleScope.launch {
            try {
                val result = VideoDownloader.downloadVideoAsH264Mp4(
                    context = this@MainActivity,
                    video = video,
                    maxHeight = maxHeight,
                    targetTreeUri = targetTreeUri,
                    processId = processId
                ) { pct, status ->
                    runOnUiThread {
                        if (pct > 0f) {
                            binding.pbDownload.isIndeterminate = false
                            binding.pbDownload.progress = pct.toInt()
                        } else {
                            binding.pbDownload.isIndeterminate = true
                        }
                        binding.tvDownloadStatus.text = status
                    }
                }
                binding.cardDownloadProgress.visibility = View.GONE
                val msg = "Enregistré : ${result.fileName}\nDossier : ${result.destinationLabel}"
                binding.tvStatus.text = msg
                Toast.makeText(this@MainActivity, msg, Toast.LENGTH_LONG).show()
            } catch (_: CancellationException) {
                binding.cardDownloadProgress.visibility = View.GONE
            } catch (e: Exception) {
                binding.cardDownloadProgress.visibility = View.GONE
                val errMsg = "Échec du téléchargement : ${e.localizedMessage}"
                binding.tvStatus.text = errMsg
                Toast.makeText(this@MainActivity, errMsg, Toast.LENGTH_LONG).show()
            } finally {
                currentProcessId = null
            }
        }
    }

    private fun describeFolderUri(uri: Uri?): String {
        if (uri == null) return "Téléchargements / AtDown (par défaut)"
        val doc = DocumentFile.fromTreeUri(this, uri)
        return doc?.name?.let { "Dossier sélectionné : $it" } ?: uri.toString()
    }

    companion object {
        private const val KEY_FOLDER_URI = "folder_uri"
    }
}
