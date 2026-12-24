package com.tvlink.phone

import android.Manifest
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.tvlink.phone.databinding.FragmentFilesBinding
import com.tvlink.phone.databinding.ItemRemoteFileBinding
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class FilesFragment : Fragment() {

    private var _binding: FragmentFilesBinding? = null
    private val binding get() = _binding!!

    private lateinit var filesAdapter: RemoteFilesAdapter

    private var slideshowUris: List<Uri> = emptyList()
    private var slideshowIndex: Int = 0
    private var mediaCastActive: Boolean = false
    private var webcamFrontPref: Boolean = false
    private var webcamMicPref: Boolean = true

    private val webcamPermsLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { perms ->
        val camOk = perms[Manifest.permission.CAMERA] == true ||
            ContextCompat.checkSelfPermission(requireContext(), Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED
        if (camOk) {
            startWebcamNow()
        } else {
            Toast.makeText(requireContext(), "Нужен доступ к камере для Wi-Fi веб-камеры", Toast.LENGTH_LONG).show()
        }
    }

    private val pickFilesLauncher = registerForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments()
    ) { uris: List<Uri> ->
        if (uris.isNotEmpty()) {
            uploadUris(uris)
        }
    }

    private val pickPhotosCastLauncher = registerForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments()
    ) { uris: List<Uri> ->
        if (uris.isNotEmpty()) {
            slideshowUris = uris
            slideshowIndex = 0
            showCurrentSlideshowPhoto()
        }
    }

    private val pickVideoCastLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri != null) {
            castMediaToTv(uri, isAudioOnly = false)
        }
    }

    private val pickAudioCastLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri != null) {
            castMediaToTv(uri, isAudioOnly = true)
        }
    }

    private val mirrorAudioPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { _ ->
        // Proceed to MediaProjection prompt regardless (with or without audio)
        launchScreenCapturePrompt()
    }

    private val screenCaptureLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK && result.data != null) {
            val quality = PhonePrefs.getMirrorQuality(requireContext())
            val wantAudio = PhonePrefs.isMirrorAudioEnabled(requireContext()) &&
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
                ContextCompat.checkSelfPermission(requireContext(), Manifest.permission.RECORD_AUDIO) ==
                PackageManager.PERMISSION_GRANTED
            ScreenMirrorService.start(requireContext(), result.resultCode, result.data!!, quality, wantAudio)
            val msg = if (wantAudio) {
                "Трансляция экрана + 🔊 звука на ТВ запущена! Можно открывать игры и программы."
            } else {
                "Трансляция экрана запущена! Можно сворачивать приложение и запускать игры."
            }
            Toast.makeText(requireContext(), msg, Toast.LENGTH_LONG).show()
        } else {
            Toast.makeText(requireContext(), "Доступ к захвату экрана не выдан", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragmentFilesBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        filesAdapter = RemoteFilesAdapter(
            onDownload = { item -> downloadFile(item) },
            onOpenOnTv = { item -> openOnTv(item) },
            onDelete = { item -> deleteOnTv(item) }
        )
        binding.rvRemoteFiles.layoutManager = LinearLayoutManager(requireContext())
        binding.rvRemoteFiles.adapter = filesAdapter

        updateQualityLabel()
        updateCodecLabel()
        updateAudioToggleLabel()
        setupSubTabs()
        setupBatteryHintCard()

        binding.btnMirrorCodec.setOnClickListener {
            val next = !PhonePrefs.isMirrorH264Enabled(requireContext())
            PhonePrefs.setMirrorH264Enabled(requireContext(), next)
            updateCodecLabel()
            Toast.makeText(
                requireContext(),
                if (next) "Включён аппаратный H.264 (до 60 FPS для игр)" else "Включён режим совместимости MJPEG",
                Toast.LENGTH_SHORT
            ).show()
        }

        binding.btnScreenMirror.setOnClickListener {
            if (ScreenMirrorService.isMirroring.value) {
                ScreenMirrorService.stop(requireContext())
                Toast.makeText(requireContext(), "Трансляция экрана остановлена", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            if (!ensureConnected()) return@setOnClickListener
            val phoneIp = TvClient.getLocalWifiIp()
            if (phoneIp.isNullOrBlank()) {
                Toast.makeText(requireContext(), "Нет Wi-Fi подключения для трансляции", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            // Request RECORD_AUDIO once on Android 10+ so AudioPlaybackCapture can stream game/app sound to TV
            if (PhonePrefs.isMirrorAudioEnabled(requireContext()) &&
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
                ContextCompat.checkSelfPermission(requireContext(), Manifest.permission.RECORD_AUDIO) !=
                PackageManager.PERMISSION_GRANTED
            ) {
                mirrorAudioPermLauncher.launch(Manifest.permission.RECORD_AUDIO)
            } else {
                launchScreenCapturePrompt()
            }
        }

        binding.btnMirrorQuality.setOnClickListener {
            val next = (PhonePrefs.getMirrorQuality(requireContext()) + 1) % 3
            PhonePrefs.setMirrorQuality(requireContext(), next)
            updateQualityLabel()
        }

        binding.btnMirrorAudio.setOnClickListener {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
                Toast.makeText(
                    requireContext(),
                    "Захват звука экрана требует Android 10 и выше",
                    Toast.LENGTH_SHORT
                ).show()
                return@setOnClickListener
            }
            val next = !PhonePrefs.isMirrorAudioEnabled(requireContext())
            PhonePrefs.setMirrorAudioEnabled(requireContext(), next)
            updateAudioToggleLabel()
        }

        binding.btnSystemCast.setOnClickListener {
            try {
                startActivity(Intent(Settings.ACTION_CAST_SETTINGS))
            } catch (_: Exception) {
                try {
                    startActivity(Intent(Settings.ACTION_WIFI_SETTINGS))
                } catch (_: Exception) {
                    Toast.makeText(
                        requireContext(),
                        "Откройте «Беспроводная проекция / Smart View» в шторке телефона",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        }

        binding.btnCastPhoto.setOnClickListener {
            if (!ensureConnected()) return@setOnClickListener
            pickPhotosCastLauncher.launch(arrayOf("image/*"))
        }

        binding.btnCastVideo.setOnClickListener {
            if (!ensureConnected()) return@setOnClickListener
            pickVideoCastLauncher.launch(arrayOf("video/*"))
        }

        binding.btnCastAudio.setOnClickListener {
            if (!ensureConnected()) return@setOnClickListener
            pickAudioCastLauncher.launch(arrayOf("audio/*"))
        }

        binding.btnCastSeekBack.setOnClickListener {
            if (TvClient.isConnected()) TvClient.sendCastControl("seek_back")
        }
        binding.btnCastPlayPause.setOnClickListener {
            if (TvClient.isConnected()) TvClient.sendCastControl("play_pause")
        }
        binding.btnCastSeekFwd.setOnClickListener {
            if (TvClient.isConnected()) TvClient.sendCastControl("seek_fwd")
        }
        binding.btnCastMute.setOnClickListener {
            if (TvClient.isConnected()) TvClient.sendCastControl("mute")
        }

        binding.btnPhotoPrev.setOnClickListener {
            if (slideshowUris.isNotEmpty()) {
                slideshowIndex = (slideshowIndex - 1 + slideshowUris.size) % slideshowUris.size
                showCurrentSlideshowPhoto()
            }
        }

        binding.btnPhotoNext.setOnClickListener {
            if (slideshowUris.isNotEmpty()) {
                slideshowIndex = (slideshowIndex + 1) % slideshowUris.size
                showCurrentSlideshowPhoto()
            }
        }

        binding.btnStopCast.setOnClickListener {
            if (ScreenMirrorService.isMirroring.value) {
                ScreenMirrorService.stop(requireContext())
            }
            if (WebcamService.state.value.active) {
                WebcamService.stop(requireContext())
            }
            TvClient.sendCastStop()
            PhoneTransferService.stop(requireContext())
            slideshowUris = emptyList()
            mediaCastActive = false
            binding.layoutSlideshowControls.visibility = View.GONE
            binding.layoutCastPlayerControls.visibility = View.GONE
            binding.btnStopCast.visibility = View.GONE
            Toast.makeText(requireContext(), "Показ на ТВ остановлен", Toast.LENGTH_SHORT).show()
        }

        // ---- Wi-Fi Webcam Controls ----
        binding.btnToggleWebcam.setOnClickListener {
            if (WebcamService.state.value.active) {
                WebcamService.stop(requireContext())
                Toast.makeText(requireContext(), "Веб-камера Wi-Fi остановлена", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val phoneIp = TvClient.getLocalWifiIp()
            if (phoneIp.isNullOrBlank()) {
                Toast.makeText(requireContext(), "Подключите смартфон к Wi-Fi", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val needPerms = mutableListOf<String>()
            if (ContextCompat.checkSelfPermission(requireContext(), Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
                needPerms.add(Manifest.permission.CAMERA)
            }
            if (webcamMicPref && ContextCompat.checkSelfPermission(requireContext(), Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                needPerms.add(Manifest.permission.RECORD_AUDIO)
            }
            if (needPerms.isNotEmpty()) {
                webcamPermsLauncher.launch(needPerms.toTypedArray())
            } else {
                startWebcamNow()
            }
        }

        binding.btnWebcamSwitch.setOnClickListener {
            if (WebcamService.state.value.active) {
                WebcamService.switchCamera(requireContext())
            } else {
                webcamFrontPref = !webcamFrontPref
                binding.btnWebcamSwitch.text = if (webcamFrontPref) "🔄 Фронт" else "🔄 Тыл"
            }
        }

        binding.btnWebcamTorch.setOnClickListener {
            if (WebcamService.state.value.active) {
                WebcamService.toggleTorch(requireContext())
            } else {
                Toast.makeText(requireContext(), "Сначала включите веб-камеру", Toast.LENGTH_SHORT).show()
            }
        }

        binding.btnWebcamMic.setOnClickListener {
            webcamMicPref = !webcamMicPref
            binding.btnWebcamMic.text = if (webcamMicPref) "🎙 Мик: Вкл" else "🔇 Мик: Выкл"
            binding.btnWebcamMic.setTextColor(
                ContextCompat.getColor(
                    requireContext(),
                    if (webcamMicPref) R.color.status_ok else R.color.text_secondary
                )
            )
            if (WebcamService.state.value.active) {
                Toast.makeText(requireContext(), "Перезапустите камеру для смены микрофона", Toast.LENGTH_SHORT).show()
            }
        }

        binding.btnWebcamToTv.setOnClickListener {
            if (!WebcamService.state.value.active) {
                Toast.makeText(requireContext(), "Сначала включите веб-камеру Wi-Fi", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            if (!ensureConnected()) return@setOnClickListener
            WebcamService.castToTv(requireContext())
            Toast.makeText(requireContext(), "Веб-камера выведена на Android TV!", Toast.LENGTH_SHORT).show()
        }

        binding.btnCopyWebcamUrl.setOnClickListener {
            val st = WebcamService.state.value
            if (st.viewUrl.isNotBlank()) {
                val cm = requireContext().getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("RemoteTV Webcam", st.viewUrl))
                Toast.makeText(
                    requireContext(),
                    "Скопировано: ${st.viewUrl} (OBS: ${st.streamUrl})",
                    Toast.LENGTH_LONG
                ).show()
            }
        }

        binding.btnPickAndSend.setOnClickListener {
            if (!ensureConnected()) return@setOnClickListener
            pickFilesLauncher.launch(arrayOf("*/*"))
        }

        binding.btnRefreshRemoteFiles.setOnClickListener {
            refreshRemoteFiles()
        }

        binding.btnCancelTransfer.setOnClickListener {
            TvClient.cancelActiveTransfer()
        }

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    WebcamService.state.collect { ws ->
                        if (ws.active) {
                            binding.btnToggleWebcam.setBackgroundResource(R.drawable.bg_accent_btn)
                            binding.btnToggleWebcam.text = "⏹ Остановить веб-камеру Wi-Fi"
                            binding.btnWebcamSwitch.text = if (ws.useFrontCamera) "🔄 Фронт" else "🔄 Тыл"
                            binding.btnWebcamTorch.text = if (ws.torchOn) "🔦 Вкл" else "🔦 Свет"
                            binding.layoutWebcamUrl.visibility = View.VISIBLE
                            binding.tvWebcamUrl.text = "Браузер: ${ws.viewUrl}\nOBS: ${ws.streamUrl}"
                        } else {
                            binding.btnToggleWebcam.setBackgroundResource(R.drawable.bg_round_btn)
                            binding.btnToggleWebcam.text = "📷 Включить веб-камеру Wi-Fi"
                            binding.btnWebcamSwitch.text = if (webcamFrontPref) "🔄 Фронт" else "🔄 Тыл"
                            binding.btnWebcamTorch.text = "🔦 Свет"
                            binding.layoutWebcamUrl.visibility = View.GONE
                        }
                    }
                }
                launch {
                    ScreenMirrorService.isMirroring.collect { active ->
                        if (active) {
                            binding.btnScreenMirror.text = "⏹ Остановить трансляцию экрана"
                            binding.btnStopCast.visibility = View.VISIBLE
                        } else {
                            binding.btnScreenMirror.text = "📱 Транслировать экран телефона на ТВ"
                            if (slideshowUris.isEmpty() && !mediaCastActive) {
                                binding.btnStopCast.visibility = View.GONE
                            }
                        }
                    }
                }
                launch {
                    TvClient.transferProgress.collect { p ->
                        binding.layoutTransferProgress.visibility = if (p.active) View.VISIBLE else View.GONE
                        if (p.active) {
                            binding.tvTransferTitle.text = p.title
                            val pct = if (p.totalBytes > 0) {
                                ((p.transferredBytes * 100) / p.totalBytes).toInt().coerceIn(0, 100)
                            } else {
                                0
                            }
                            binding.pbTransfer.progress = pct
                            val speedText = if (p.bytesPerSec > 0) {
                                "${TvClient.formatSize(p.bytesPerSec)}/с"
                            } else {
                                "подготовка..."
                            }
                            binding.tvTransferStats.text =
                                "$pct% · ${TvClient.formatSize(p.transferredBytes)} / ${TvClient.formatSize(p.totalBytes)} · $speedText"
                        }
                    }
                }
                launch {
                    TvClient.connectionStatus.collect { status ->
                        if (status is ConnectionStatus.Connected) {
                            refreshRemoteFiles()
                            val pending = (activity as? MainActivity)?.consumePendingShareUris().orEmpty()
                            if (pending.isNotEmpty()) {
                                binding.btnSubTabFiles.performClick()
                                uploadUris(pending)
                            }
                        } else {
                            filesAdapter.submit(emptyList())
                            binding.tvRemoteFilesEmpty.visibility = View.VISIBLE
                            binding.tvRemoteFilesEmpty.text = "Подключитесь к RemoteTV-TV, чтобы передавать файлы и транслировать экран."
                        }
                    }
                }
            }
        }
    }

    private fun startWebcamNow() {
        val quality = PhonePrefs.getMirrorQuality(requireContext())
        WebcamService.start(
            context = requireContext(),
            frontCamera = webcamFrontPref,
            enableMic = webcamMicPref,
            quality = quality,
            autoCastToTv = TvClient.isConnected()
        )
        val ip = TvClient.getLocalWifiIp().orEmpty()
        val msg = if (TvClient.isConnected()) {
            "📷 Веб-камера запущена на ТВ и доступна по http://$ip:45895/"
        } else {
            "📷 Веб-камера запущена! Откройте на ПК: http://$ip:45895/"
        }
        Toast.makeText(requireContext(), msg, Toast.LENGTH_LONG).show()
    }

    private fun launchScreenCapturePrompt() {
        try {
            val mpm = requireContext().getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            screenCaptureLauncher.launch(mpm.createScreenCaptureIntent())
        } catch (e: Exception) {
            Toast.makeText(
                requireContext(),
                "Система не разрешила захват экрана: ${e.localizedMessage}",
                Toast.LENGTH_LONG
            ).show()
        }
    }

    private fun setupSubTabs() {
        fun showCastTab(showCast: Boolean) {
            binding.layoutCastSection.visibility = if (showCast) View.VISIBLE else View.GONE
            binding.layoutFilesSection.visibility = if (showCast) View.GONE else View.VISIBLE

            binding.btnSubTabCast.setBackgroundResource(
                if (showCast) R.drawable.bg_accent_btn else R.drawable.bg_round_btn
            )
            binding.btnSubTabCast.setTextColor(
                if (showCast) 0xFFFFFFFF.toInt() else ContextCompat.getColor(requireContext(), R.color.text_secondary)
            )
            binding.btnSubTabFiles.setBackgroundResource(
                if (!showCast) R.drawable.bg_accent_btn else R.drawable.bg_round_btn
            )
            binding.btnSubTabFiles.setTextColor(
                if (!showCast) 0xFFFFFFFF.toInt() else ContextCompat.getColor(requireContext(), R.color.text_secondary)
            )
        }

        binding.btnSubTabCast.setOnClickListener { showCastTab(true) }
        binding.btnSubTabFiles.setOnClickListener { showCastTab(false) }
        showCastTab(true)
    }

    private fun setupBatteryHintCard() {
        val ctx = requireContext()
        if (PhonePrefs.isBatteryHintDismissed(ctx) ||
            BatteryOptimizationHelper.isIgnoringBatteryOptimizations(ctx)
        ) {
            binding.cardBatteryHint.visibility = View.GONE
            return
        }
        val hint = BatteryOptimizationHelper.getBrandHint()
        binding.tvBatteryBrandTitle.text = "🔋 Энергосбережение: ${hint.brandTitle}"
        binding.tvBatteryHintBody.text = hint.instruction
        binding.cardBatteryHint.visibility = View.VISIBLE

        binding.btnOpenBatterySettings.setOnClickListener {
            BatteryOptimizationHelper.openBestBatterySettings(ctx)
        }
        binding.btnDismissBatteryHint.setOnClickListener {
            PhonePrefs.setBatteryHintDismissed(ctx, true)
            binding.cardBatteryHint.visibility = View.GONE
        }
    }

    private fun updateCodecLabel() {
        val h264 = PhonePrefs.isMirrorH264Enabled(requireContext())
        if (h264) {
            binding.btnMirrorCodec.text = "⚡ H.264"
            binding.btnMirrorCodec.setTextColor(ContextCompat.getColor(requireContext(), R.color.status_ok))
        } else {
            binding.btnMirrorCodec.text = "MJPEG"
            binding.btnMirrorCodec.setTextColor(ContextCompat.getColor(requireContext(), R.color.accent_blue))
        }
    }

    private fun updateQualityLabel() {
        val label = when (PhonePrefs.getMirrorQuality(requireContext())) {
            0 -> "480p (Игры)"
            2 -> "1080p (HD)"
            else -> "720p"
        }
        binding.btnMirrorQuality.text = label
    }

    private fun updateAudioToggleLabel() {
        val enabled = PhonePrefs.isMirrorAudioEnabled(requireContext()) && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
        if (enabled) {
            binding.btnMirrorAudio.text = "🔊 Звук: Вкл"
            binding.btnMirrorAudio.setTextColor(ContextCompat.getColor(requireContext(), R.color.status_ok))
        } else {
            binding.btnMirrorAudio.text = "🔇 Звук: Выкл"
            binding.btnMirrorAudio.setTextColor(ContextCompat.getColor(requireContext(), R.color.text_secondary))
        }
    }

    private fun showCurrentSlideshowPhoto() {
        if (!ensureConnected() || slideshowUris.isEmpty()) return
        val phoneIp = TvClient.getLocalWifiIp()
        if (phoneIp.isNullOrBlank()) {
            Toast.makeText(requireContext(), "Не найден локальный Wi-Fi IP телефона", Toast.LENGTH_SHORT).show()
            return
        }
        val uri = slideshowUris[slideshowIndex]
        val (name, mime, _) = PhoneMediaServer.setMediaToServe(requireContext(), uri, "image/jpeg")
        PhoneTransferService.start(requireContext(), "Показ фото на ТВ: $name")
        val url = PhoneMediaServer.buildMediaUrl(phoneIp)
        TvClient.sendCastMedia("image", url, name, mime)

        mediaCastActive = false
        binding.layoutCastPlayerControls.visibility = View.GONE
        binding.btnStopCast.visibility = View.VISIBLE
        if (slideshowUris.size > 1) {
            binding.layoutSlideshowControls.visibility = View.VISIBLE
            binding.tvPhotoIndex.text = "Фото ${slideshowIndex + 1} / ${slideshowUris.size}"
        } else {
            binding.layoutSlideshowControls.visibility = View.GONE
        }
        Toast.makeText(requireContext(), "Фото открыто на ТВ: $name", Toast.LENGTH_SHORT).show()
    }

    private fun castMediaToTv(uri: Uri, isAudioOnly: Boolean) {
        if (!ensureConnected()) return
        val phoneIp = TvClient.getLocalWifiIp()
        if (phoneIp.isNullOrBlank()) {
            Toast.makeText(requireContext(), "Не найден локальный Wi-Fi IP телефона", Toast.LENGTH_SHORT).show()
            return
        }
        val fallbackMime = if (isAudioOnly) "audio/mpeg" else "video/mp4"
        val (name, mime, _) = PhoneMediaServer.setMediaToServe(requireContext(), uri, fallbackMime)
        val type = if (isAudioOnly) "audio" else "video"
        PhoneTransferService.start(
            requireContext(),
            if (isAudioOnly) "Музыка на ТВ: $name" else "Видео со звуком на ТВ: $name"
        )
        val url = PhoneMediaServer.buildMediaUrl(phoneIp)
        TvClient.sendCastMedia(type, url, name, mime)

        slideshowUris = emptyList()
        mediaCastActive = true
        binding.layoutSlideshowControls.visibility = View.GONE
        binding.layoutCastPlayerControls.visibility = View.VISIBLE
        binding.btnStopCast.visibility = View.VISIBLE
        Toast.makeText(
            requireContext(),
            if (isAudioOnly) "🎵 Музыка запущена на ТВ!" else "🎬 Видео со звуком запущено на ТВ (ExoPlayer)!",
            Toast.LENGTH_LONG
        ).show()
    }

    fun uploadUris(uris: List<Uri>) {
        if (!ensureConnected()) return
        viewLifecycleOwner.lifecycleScope.launch {
            PhoneTransferService.start(requireContext(), "Отправка файлов на ТВ (${uris.size})...")
            var okCount = 0
            try {
                for (uri in uris) {
                    val res = TvClient.uploadFileFromUri(requireContext(), uri)
                    if (res.isSuccess) {
                        okCount++
                    } else {
                        val err = res.exceptionOrNull()?.message ?: "Ошибка"
                        Toast.makeText(requireContext(), "Ошибка отправки: $err", Toast.LENGTH_LONG).show()
                        break
                    }
                }
            } finally {
                PhoneTransferService.stop(requireContext())
            }
            if (okCount > 0) {
                Toast.makeText(
                    requireContext(),
                    "Отправлено файлов на ТВ: $okCount (Downloads/TV-Link)",
                    Toast.LENGTH_LONG
                ).show()
                refreshRemoteFiles()
            }
        }
    }

    private fun refreshRemoteFiles() {
        if (!TvClient.isConnected()) return
        viewLifecycleOwner.lifecycleScope.launch {
            val res = TvClient.fetchRemoteFiles()
            if (res.isSuccess) {
                val list = res.getOrDefault(emptyList())
                filesAdapter.submit(list)
                binding.tvRemoteFilesHeader.text = "ФАЙЛЫ НА ANDROID TV (Downloads/TV-Link · ${list.size})"
                binding.tvRemoteFilesEmpty.visibility = if (list.isEmpty()) View.VISIBLE else View.GONE
                if (list.isEmpty()) {
                    binding.tvRemoteFilesEmpty.text = "Папка TV-Link на Android TV пока пуста."
                }
            } else {
                Toast.makeText(
                    requireContext(),
                    "Не удалось получить список файлов: ${res.exceptionOrNull()?.message}",
                    Toast.LENGTH_SHORT
                ).show()
            }
        }
    }

    private fun downloadFile(item: TvFileItem) {
        if (!ensureConnected()) return
        viewLifecycleOwner.lifecycleScope.launch {
            PhoneTransferService.start(requireContext(), "Скачивание с ТВ: ${item.name}")
            val res = try {
                TvClient.downloadFileToPhone(requireContext(), item)
            } finally {
                PhoneTransferService.stop(requireContext())
            }
            if (res.isSuccess) {
                Toast.makeText(
                    requireContext(),
                    "Скачано в Downloads/TV-Link/${item.name}",
                    Toast.LENGTH_LONG
                ).show()
            } else {
                Toast.makeText(
                    requireContext(),
                    "Ошибка скачивания: ${res.exceptionOrNull()?.message}",
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    private fun openOnTv(item: TvFileItem) {
        if (!ensureConnected()) return
        viewLifecycleOwner.lifecycleScope.launch {
            val res = TvClient.openRemoteFile(item.name)
            if (res.isSuccess) {
                Toast.makeText(requireContext(), "Открыто на Android TV: ${item.name}", Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(requireContext(), "Не удалось открыть на ТВ", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun deleteOnTv(item: TvFileItem) {
        if (!ensureConnected()) return
        viewLifecycleOwner.lifecycleScope.launch {
            val res = TvClient.deleteRemoteFile(item.name)
            if (res.isSuccess) {
                Toast.makeText(requireContext(), "Удалено с ТВ: ${item.name}", Toast.LENGTH_SHORT).show()
                refreshRemoteFiles()
            } else {
                Toast.makeText(requireContext(), "Ошибка удаления", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun ensureConnected(): Boolean {
        if (!TvClient.isConnected()) {
            Toast.makeText(requireContext(), "Сначала подключитесь к RemoteTV-TV на телевизоре", Toast.LENGTH_SHORT).show()
            (activity as? MainActivity)?.openConnectDialog()
            return false
        }
        return true
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }

    private class RemoteFilesAdapter(
        private val onDownload: (TvFileItem) -> Unit,
        private val onOpenOnTv: (TvFileItem) -> Unit,
        private val onDelete: (TvFileItem) -> Unit
    ) : RecyclerView.Adapter<RemoteFilesAdapter.VH>() {

        private val items = mutableListOf<TvFileItem>()
        private val dateFmt = SimpleDateFormat("dd.MM.yyyy HH:mm", Locale.getDefault())

        fun submit(list: List<TvFileItem>) {
            items.clear()
            items.addAll(list)
            notifyDataSetChanged()
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val b = ItemRemoteFileBinding.inflate(LayoutInflater.from(parent.context), parent, false)
            return VH(b)
        }

        override fun onBindViewHolder(holder: VH, position: Int) {
            val item = items[position]
            holder.binding.tvRemoteFileName.text = item.name
            holder.binding.tvRemoteFileMeta.text =
                "${TvClient.formatSize(item.size)} · ${dateFmt.format(Date(item.lastModified))}"
            holder.binding.btnOpenOnTv.text =
                if (item.name.endsWith(".apk", true)) "▶ Установить" else "▶ На ТВ"
            holder.binding.btnDownloadToPhone.setOnClickListener { onDownload(item) }
            holder.binding.btnOpenOnTv.setOnClickListener { onOpenOnTv(item) }
            holder.binding.btnDeleteOnTv.setOnClickListener { onDelete(item) }
        }

        override fun getItemCount(): Int = items.size

        class VH(val binding: ItemRemoteFileBinding) : RecyclerView.ViewHolder(binding.root)
    }
}
