package com.tvlink.tv

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.InputMethodManager
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.tvlink.tv.databinding.ActivityMainBinding
import com.tvlink.tv.databinding.ItemTvFileBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var fileAdapter: TvFilesAdapter

    private val notifPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { /* optional */ }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED
            ) {
                notifPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }

        setupRecycler()
        setupButtons()
        setupTvFocusAnimations()
        observeServiceState()

        // Start receiver server automatically when TV app opens
        TvBridgeService.start(this)

        // Ensure TV remote immediately focuses an actionable button
        binding.root.post {
            if (TvRemoteAccessibilityService.instance == null) {
                binding.btnOpenAccessibility.requestFocus()
            } else {
                binding.btnToggleServer.requestFocus()
            }
        }
    }

    private fun setupTvFocusAnimations() {
        val buttons = listOf(
            binding.btnToggleServer,
            binding.btnRegenPin,
            binding.btnTogglePin,
            binding.btnToggleAutostart,
            binding.btnOpenAccessibility,
            binding.btnOpenOverlay,
            binding.btnOpenIme,
            binding.btnOpenInstall,
            binding.btnRefreshFiles
        )
        for (btn in buttons) {
            btn.setOnFocusChangeListener { v, hasFocus ->
                v.animate()
                    .scaleX(if (hasFocus) 1.05f else 1.0f)
                    .scaleY(if (hasFocus) 1.05f else 1.0f)
                    .setDuration(110L)
                    .start()
            }
        }
    }

    override fun onResume() {
        super.onResume()
        refreshIpAndPin()
        refreshPermissionStatuses()
        refreshFilesList()
    }

    private fun setupRecycler() {
        fileAdapter = TvFilesAdapter(
            onOpen = { item ->
                val ok = FileStorageHelper.openFileOnTv(this, item.name)
                if (!ok) {
                    Toast.makeText(this, "Нет приложения для открытия ${item.name}", Toast.LENGTH_SHORT).show()
                }
            },
            onDelete = { item ->
                lifecycleScope.launch(Dispatchers.IO) {
                    FileStorageHelper.deleteFile(applicationContext, item.name)
                    withContext(Dispatchers.Main) {
                        refreshFilesList()
                    }
                }
            }
        )
        binding.rvFiles.layoutManager = LinearLayoutManager(this)
        binding.rvFiles.adapter = fileAdapter
    }

    private fun setupButtons() {
        binding.btnToggleServer.setOnClickListener {
            if (TvBridgeService.uiState.value.running) {
                TvBridgeService.stop(this)
            } else {
                TvBridgeService.start(this)
            }
        }

        binding.btnRegenPin.setOnClickListener {
            TvPrefs.regeneratePin(this)
            refreshIpAndPin()
            Toast.makeText(this, "Новый PIN-код создан", Toast.LENGTH_SHORT).show()
        }

        binding.btnTogglePin.setOnClickListener {
            val next = !TvPrefs.isPinEnabled(this)
            TvPrefs.setPinEnabled(this, next)
            refreshIpAndPin()
        }

        binding.btnToggleAutostart.setOnClickListener {
            val next = !TvPrefs.isAutoStartEnabled(this)
            TvPrefs.setAutoStartEnabled(this, next)
            refreshIpAndPin()
        }

        binding.btnOpenAccessibility.setOnClickListener {
            openSettingsSafe(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }

        binding.btnOpenOverlay.setOnClickListener {
            val intent = Intent(
                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:$packageName")
            )
            openSettingsSafe(intent)
        }

        binding.btnOpenIme.setOnClickListener {
            openSettingsSafe(Intent(Settings.ACTION_INPUT_METHOD_SETTINGS))
        }

        binding.btnOpenInstall.setOnClickListener {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val intent = Intent(
                    Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:$packageName")
                )
                openSettingsSafe(intent)
            } else {
                openSettingsSafe(Intent(Settings.ACTION_SECURITY_SETTINGS))
            }
        }

        binding.btnRefreshFiles.setOnClickListener {
            refreshIpAndPin()
            refreshPermissionStatuses()
            refreshFilesList()
        }
    }

    private fun openSettingsSafe(intent: Intent) {
        try {
            startActivity(intent)
        } catch (_: Exception) {
            try {
                startActivity(Intent(Settings.ACTION_SETTINGS))
            } catch (_: Exception) {
                Toast.makeText(this, "Откройте Настройки Android TV вручную", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun observeServiceState() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                var lastFilesVer = -1
                TvBridgeService.uiState.collect { state ->
                    if (state.running) {
                        binding.tvStatusBadge.text = "● Сервер активен"
                        binding.tvStatusBadge.setTextColor(ContextCompat.getColor(this@MainActivity, R.color.status_ok))
                        binding.btnToggleServer.text = "Остановить сервер"
                    } else {
                        binding.tvStatusBadge.text = "● Остановлен"
                        binding.tvStatusBadge.setTextColor(ContextCompat.getColor(this@MainActivity, R.color.status_err))
                        binding.btnToggleServer.text = "Запустить сервер"
                    }

                    if (state.connectedClientName != null) {
                        binding.tvConnectedClient.text =
                            "Подключён смартфон: ${state.connectedClientName} (${state.connectedClientIp})"
                        binding.tvConnectedClient.setTextColor(ContextCompat.getColor(this@MainActivity, R.color.status_ok))
                    } else {
                        binding.tvConnectedClient.text = "Ожидание подключения смартфона по Wi-Fi..."
                        binding.tvConnectedClient.setTextColor(ContextCompat.getColor(this@MainActivity, R.color.text_secondary))
                    }

                    binding.tvEventLog.text = if (state.logs.isEmpty()) {
                        "Готов к работе."
                    } else {
                        state.logs.take(10).joinToString("\n")
                    }

                    if (state.filesVersion != lastFilesVer) {
                        lastFilesVer = state.filesVersion
                        refreshFilesList()
                    }
                }
            }
        }
    }

    private fun refreshIpAndPin() {
        val net = NetworkUtils.getLocalNetworkInfo()
        val ipText = if (net.allIps.isNotEmpty()) {
            net.allIps.joinToString("  /  ")
        } else {
            "Нет подключения к Wi-Fi / LAN"
        }
        binding.tvIpAddress.text = ipText

        val pinEnabled = TvPrefs.isPinEnabled(this)
        val pin = TvPrefs.getPin(this)
        binding.tvPinCode.text = if (pinEnabled) pin else "ОТКЛ"
        binding.btnTogglePin.text = if (pinEnabled) "PIN: Вкл" else "PIN: Выкл"

        val autoStart = TvPrefs.isAutoStartEnabled(this)
        binding.btnToggleAutostart.text = if (autoStart) "Автозапуск: Вкл" else "Автозапуск: Выкл"

        val primaryIp = net.primaryIp
        if (!primaryIp.isNullOrBlank()) {
            val pinParam = if (pinEnabled) "&pin=$pin" else ""
            val qrPayload = "${com.tvlink.shared.TvLinkProtocol.QR_SCHEME}?ip=$primaryIp&port=${TvPrefs.TCP_CONTROL_PORT}$pinParam"
            val qrBmp = QrCodeHelper.generateQrBitmap(qrPayload, 260)
            binding.ivQrConnect.setImageBitmap(qrBmp)
            binding.ivQrConnect.visibility = View.VISIBLE
        } else {
            binding.ivQrConnect.visibility = View.INVISIBLE
        }
    }

    private fun refreshPermissionStatuses() {
        val accOk = TvRemoteAccessibilityService.instance != null
        if (accOk) {
            binding.tvPermAccessibility.text = "✓ 1. Служба управления (Спец. возможности) — ВКЛЮЧЕНА"
            binding.tvPermAccessibility.setTextColor(ContextCompat.getColor(this, R.color.status_ok))
            binding.btnOpenAccessibility.text = "Открыть"
        } else {
            binding.tvPermAccessibility.text = "⚠ 1. Служба управления (Спец. возможности) — НЕ ВКЛЮЧЕНА"
            binding.tvPermAccessibility.setTextColor(ContextCompat.getColor(this, R.color.status_warn))
            binding.btnOpenAccessibility.text = "Включить"
        }

        val overlayOk = accOk || Settings.canDrawOverlays(this)
        if (overlayOk) {
            binding.tvPermOverlay.text = "✓ 2. Курсор мыши поверх приложений — ГОТОВ"
            binding.tvPermOverlay.setTextColor(ContextCompat.getColor(this, R.color.status_ok))
        } else {
            binding.tvPermOverlay.text = "⚠ 2. Отображение поверх окон (Курсор мыши)"
            binding.tvPermOverlay.setTextColor(ContextCompat.getColor(this, R.color.status_warn))
        }

        val imeEnabled = isOurImeEnabled()
        if (imeEnabled) {
            binding.tvPermIme.text = "✓ 3. Клавиатура TV-Link — ВКЛЮЧЕНА"
            binding.tvPermIme.setTextColor(ContextCompat.getColor(this, R.color.status_ok))
        } else {
            binding.tvPermIme.text = "○ 3. Клавиатура TV-Link (опционально для браузеров/WebView)"
            binding.tvPermIme.setTextColor(ContextCompat.getColor(this, R.color.text_secondary))
        }

        val installOk = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            packageManager.canRequestPackageInstalls()
        } else {
            true
        }
        if (installOk) {
            binding.tvPermInstall.text = "✓ 4. Установка APK-файлов — РАЗРЕШЕНА"
            binding.tvPermInstall.setTextColor(ContextCompat.getColor(this, R.color.status_ok))
        } else {
            binding.tvPermInstall.text = "○ 4. Установка APK-файлов (опционально)"
            binding.tvPermInstall.setTextColor(ContextCompat.getColor(this, R.color.text_secondary))
        }
    }

    private fun isOurImeEnabled(): Boolean {
        return try {
            val imm = getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager
            imm.enabledInputMethodList.any { it.packageName == packageName }
        } catch (_: Exception) {
            false
        }
    }

    private fun refreshFilesList() {
        lifecycleScope.launch(Dispatchers.IO) {
            val files = FileStorageHelper.listFiles(applicationContext)
            withContext(Dispatchers.Main) {
                fileAdapter.submitList(files)
                binding.tvFilesEmpty.visibility = if (files.isEmpty()) View.VISIBLE else View.GONE
                binding.rvFiles.visibility = if (files.isEmpty()) View.GONE else View.VISIBLE
                binding.tvFilesHeader.text = "ПОЛУЧЕННЫЕ ФАЙЛЫ (Downloads/TV-Link · ${files.size})"
            }
        }
    }

    private class TvFilesAdapter(
        private val onOpen: (StoredFileInfo) -> Unit,
        private val onDelete: (StoredFileInfo) -> Unit
    ) : RecyclerView.Adapter<TvFilesAdapter.VH>() {

        private val items = mutableListOf<StoredFileInfo>()
        private val dateFmt = SimpleDateFormat("dd.MM.yyyy HH:mm", Locale.getDefault())

        fun submitList(list: List<StoredFileInfo>) {
            items.clear()
            items.addAll(list)
            notifyDataSetChanged()
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val b = ItemTvFileBinding.inflate(LayoutInflater.from(parent.context), parent, false)
            return VH(b)
        }

        override fun onBindViewHolder(holder: VH, position: Int) {
            val item = items[position]
            holder.binding.tvFileName.text = item.name
            holder.binding.tvFileMeta.text =
                "${FileStorageHelper.formatSize(item.size)} · ${dateFmt.format(Date(item.lastModified))}"
            holder.binding.btnOpenFile.text = if (item.name.endsWith(".apk", true)) "Установить" else "Открыть"
            holder.binding.btnOpenFile.setOnClickListener { onOpen(item) }
            holder.binding.btnDeleteFile.setOnClickListener { onDelete(item) }
        }

        override fun getItemCount(): Int = items.size

        class VH(val binding: ItemTvFileBinding) : RecyclerView.ViewHolder(binding.root)
    }
}
