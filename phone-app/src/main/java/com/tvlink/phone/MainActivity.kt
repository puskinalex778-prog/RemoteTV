package com.tvlink.phone

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import com.tvlink.phone.databinding.ActivityMainBinding
import com.tvlink.phone.databinding.DialogAtvPairBinding
import com.tvlink.phone.databinding.DialogConnectBinding
import com.tvlink.phone.databinding.ItemDiscoveredTvBinding
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private var connectDialog: AlertDialog? = null
    private var pairDialog: AlertDialog? = null
    private var scanCollectorJob: Job? = null
    private val pendingShareUris = mutableListOf<Uri>()

    private val notifPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { /* optional */ }

    private val qrScanLauncher = registerForActivityResult(ScanContract()) { result ->
        val raw = result.contents ?: return@registerForActivityResult
        try {
            val uri = Uri.parse(raw)
            val ip = uri.getQueryParameter("ip") ?: raw.trim()
            val port = uri.getQueryParameter("port")?.toIntOrNull() ?: TvClient.DEFAULT_TCP_PORT
            val pin = uri.getQueryParameter("pin").orEmpty()
            if (ip.isNotBlank()) {
                connectDialog?.dismiss()
                TvClient.connect(this, ip, pin, port, alsoConnectNative = true)
                Toast.makeText(this, "Подключение по QR к $ip...", Toast.LENGTH_SHORT).show()
            }
        } catch (_: Exception) {
            Toast.makeText(this, "Неверный QR-код", Toast.LENGTH_SHORT).show()
        }
    }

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

        setupNavigation(savedInstanceState == null)
        setupTopBar()
        observeConnection()
        observeTimerWarnings()

        val lastIp = PhonePrefs.getLastIp(this)
        if (lastIp.isNotBlank() && !TvClient.isAnyRemoteConnected()) {
            TvClient.connect(this, lastIp, PhonePrefs.getPinForIp(this, lastIp))
        }

        handleIncomingShareIntent(intent)
    }

    override fun onResume() {
        super.onResume()
        // Smart auto-reconnect when returning from sleep / background
        val lastIp = PhonePrefs.getLastIp(this)
        if (lastIp.isNotBlank()) {
            val nativeState = AtvRemoteV2Client.state.value
            if (nativeState is NativeRemoteState.Disconnected) {
                AtvRemoteV2Client.connect(applicationContext, lastIp)
            }
            if (TvClient.connectionStatus.value is ConnectionStatus.Disconnected &&
                !TvClient.isConnected() &&
                nativeState !is NativeRemoteState.Idle
            ) {
                TvClient.connect(this, lastIp, PhonePrefs.getPinForIp(this, lastIp), alsoConnectNative = false)
            }
        }
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        // Use phone hardware volume buttons to control Android TV volume when connected
        if (TvClient.isAnyRemoteConnected()) {
            when (keyCode) {
                KeyEvent.KEYCODE_VOLUME_UP -> {
                    TvClient.sendKey("VOL_UP")
                    return true
                }
                KeyEvent.KEYCODE_VOLUME_DOWN -> {
                    TvClient.sendKey("VOL_DOWN")
                    return true
                }
            }
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIncomingShareIntent(intent)
    }

    fun consumePendingShareUris(): List<Uri> {
        val copy = pendingShareUris.toList()
        pendingShareUris.clear()
        return copy
    }

    private fun handleIncomingShareIntent(intent: Intent?) {
        if (intent == null) return
        val action = intent.action ?: return
        if (action == Intent.ACTION_SEND) {
            val sharedText = intent.getStringExtra(Intent.EXTRA_TEXT)
            val streamUri = getParcelableUri(intent, Intent.EXTRA_STREAM)
            val mime = intent.type.orEmpty().lowercase()
            if (streamUri != null) {
                val isMedia = mime.startsWith("image/") || mime.startsWith("video/") || mime.startsWith("audio/")
                if (isMedia && TvClient.isConnected()) {
                    showShareMediaChoiceDialog(streamUri, mime)
                } else {
                    pendingShareUris.add(streamUri)
                    binding.bottomNav.selectedItemId = R.id.nav_files
                    if (!TvClient.isConnected()) {
                        Toast.makeText(this, "Подключитесь к ТВ для показа/отправки файла", Toast.LENGTH_LONG).show()
                        openConnectDialog()
                    }
                }
            } else if (!sharedText.isNullOrBlank()) {
                if (TvClient.isAnyRemoteConnected()) {
                    val trimmed = sharedText.trim()
                    val urlMatch = Regex("https?://\\S+", RegexOption.IGNORE_CASE).find(trimmed)?.value
                    if (urlMatch != null) {
                        TvClient.openUrlOnTv(urlMatch)
                        PhonePrefs.addHistory(this, urlMatch)
                        Toast.makeText(this, "🌐 Ссылка открыта на Android TV!", Toast.LENGTH_LONG).show()
                    } else {
                        TvClient.setTvClipboard(trimmed, paste = true)
                        PhonePrefs.addHistory(this, trimmed)
                        Toast.makeText(this, "Текст отправлен на Android TV", Toast.LENGTH_LONG).show()
                    }
                } else {
                    Toast.makeText(this, "Подключитесь к ТВ для передачи текста или ссылки", Toast.LENGTH_LONG).show()
                    openConnectDialog()
                }
            }
        } else if (action == Intent.ACTION_SEND_MULTIPLE) {
            val uris = getParcelableUriList(intent, Intent.EXTRA_STREAM)
            if (uris.isNotEmpty()) {
                pendingShareUris.addAll(uris)
                binding.bottomNav.selectedItemId = R.id.nav_files
                if (!TvClient.isConnected()) {
                    Toast.makeText(this, "Подключитесь к ТВ для отправки файлов", Toast.LENGTH_LONG).show()
                    openConnectDialog()
                }
            }
        }
    }

    private fun showShareMediaChoiceDialog(uri: Uri, mime: String) {
        val castType = when {
            mime.startsWith("image/") -> "image"
            mime.startsWith("audio/") -> "audio"
            else -> "video"
        }
        val label = when (castType) {
            "image" -> "фото"
            "audio" -> "аудио"
            else -> "видео"
        }
        AlertDialog.Builder(this)
            .setTitle("Отправить $label на Android TV")
            .setMessage("Можно сразу показать по Wi-Fi без сохранения в память ТВ, либо скопировать файл в Downloads/TV-Link.")
            .setPositiveButton("📺 Показать сейчас") { _, _ ->
                val phoneIp = TvClient.getLocalWifiIp()
                if (phoneIp.isNullOrBlank()) {
                    Toast.makeText(this, "Не найден локальный Wi-Fi IP", Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                val (name, actualMime, _) = PhoneMediaServer.setMediaToServe(this, uri, mime)
                PhoneTransferService.start(this, "Показ на ТВ: $name")
                val url = PhoneMediaServer.buildMediaUrl(phoneIp)
                TvClient.sendCastMedia(castType, url, name, actualMime)
                Toast.makeText(this, "Открыто на Android TV: $name", Toast.LENGTH_LONG).show()
            }
            .setNeutralButton("📤 Сохранить на ТВ") { _, _ ->
                pendingShareUris.add(uri)
                binding.bottomNav.selectedItemId = R.id.nav_files
            }
            .setNegativeButton("Отмена", null)
            .show()
    }

    @Suppress("DEPRECATION")
    private fun getParcelableUri(intent: Intent, key: String): Uri? {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(key, Uri::class.java)
        } else {
            intent.getParcelableExtra(key)
        }
    }

    @Suppress("DEPRECATION")
    private fun getParcelableUriList(intent: Intent, key: String): List<Uri> {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableArrayListExtra(key, Uri::class.java).orEmpty()
        } else {
            intent.getParcelableArrayListExtra<Uri>(key).orEmpty()
        }
    }

    private fun setupNavigation(selectDefault: Boolean) {
        binding.bottomNav.setOnItemSelectedListener { item ->
            val fragment: Fragment = when (item.itemId) {
                R.id.nav_remote -> RemoteFragment()
                R.id.nav_touchpad -> TouchpadFragment()
                R.id.nav_keyboard -> KeyboardFragment()
                R.id.nav_files -> FilesFragment()
                R.id.nav_apps -> AppsFragment()
                else -> RemoteFragment()
            }
            supportFragmentManager.beginTransaction()
                .replace(R.id.fragmentContainer, fragment)
                .commit()
            true
        }
        if (selectDefault) {
            binding.bottomNav.selectedItemId = R.id.nav_remote
        }
    }

    private fun setupTopBar() {
        binding.btnConnectTop.setOnClickListener {
            openConnectDialog()
        }
        binding.btnBannerPairNow.setOnClickListener {
            val ip = TvClient.currentTargetIp() ?: PhonePrefs.getLastIp(this)
            if (ip.isNotBlank()) {
                startNativeTvPairing(ip)
            } else {
                openConnectDialog()
            }
        }
        binding.bannerNativePair.setOnClickListener {
            binding.btnBannerPairNow.performClick()
        }
        binding.tvAccWarning.setOnClickListener {
            if (TvClient.isConnected()) {
                TvClient.openAccessibilitySettingsOnTv()
                Toast.makeText(
                    this,
                    "На ТВ открыты «Спец. возможности» — включите «TV-Link Управление ТВ»",
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    private var timerWarningDialog: AlertDialog? = null

    private fun observeTimerWarnings() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    SleepTimerManager.warningEvents.collect { ev ->
                        timerWarningDialog?.dismiss()
                        val isPowerOff = ev.mode == TvTimerMode.POWER_OFF
                        val title = if (isPowerOff) "⏻ Скоро выключение ТВ" else "🌙 Скоро режим сна ТВ"
                        val body = if (isPowerOff) {
                            "Примерно через 1 минуту телевизор будет выключен.\n\n«Ок» — просто скрыть это уведомление.\n«Отменить» — остановить таймер."
                        } else {
                            "Примерно через 1 минуту телевизор перейдёт в режим сна.\n\n«Ок» — просто скрыть это уведомление.\n«Отменить» — остановить таймер."
                        }
                        timerWarningDialog = AlertDialog.Builder(this@MainActivity)
                            .setTitle(title)
                            .setMessage(body)
                            .setPositiveButton("Ок") { d, _ ->
                                // Just hide notification; timer keeps running
                                TvClient.sendTimerHide()
                                d.dismiss()
                            }
                            .setNegativeButton("Отменить") { d, _ ->
                                SleepTimerManager.cancel(notifyTv = true)
                                Toast.makeText(this@MainActivity, "Таймер отменён", Toast.LENGTH_SHORT).show()
                                d.dismiss()
                            }
                            .show()
                    }
                }
                launch {
                    SleepTimerManager.cancelledByTvEvents.collect {
                        timerWarningDialog?.dismiss()
                        Toast.makeText(this@MainActivity, "Таймер отменён с экрана ТВ", Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }
    }

    private fun observeConnection() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                combine(TvClient.connectionStatus, AtvRemoteV2Client.state) { comp, native ->
                    comp to native
                }.collect { (comp, native) ->
                    val nativeConnected = native is NativeRemoteState.Connected
                    val compConnected = comp is ConnectionStatus.Connected

                    when {
                        nativeConnected && compConnected -> {
                            val c = comp as ConnectionStatus.Connected
                            PhonePrefs.saveTvEntry(this@MainActivity, c.tvName, c.ip, c.pin)
                            binding.tvConnTitle.text = "● ${c.tvName}"
                            binding.tvConnTitle.setTextColor(ContextCompat.getColor(this@MainActivity, R.color.status_ok))
                            binding.tvConnSub.text = "${c.ip} · Пульт TV v2: ОК · Файлы/Экран: ОК"
                            binding.btnConnectTop.text = "Сменить"
                            binding.bannerNativePair.visibility = View.GONE
                            binding.tvAccWarning.visibility = View.GONE
                            RemoteNotificationHelper.showConnectedNotification(this@MainActivity, c.tvName)
                            connectDialog?.dismiss()
                        }
                        nativeConnected -> {
                            val n = native as NativeRemoteState.Connected
                            PhonePrefs.saveTvEntry(this@MainActivity, n.tvModel, n.ip, PhonePrefs.getPinForIp(this@MainActivity, n.ip))
                            binding.tvConnTitle.text = "● ${n.tvModel}"
                            binding.tvConnTitle.setTextColor(ContextCompat.getColor(this@MainActivity, R.color.status_ok))
                            binding.tvConnSub.text = "${n.ip} · Системный пульт TV v2: ОК"
                            binding.btnConnectTop.text = "Сменить"
                            binding.bannerNativePair.visibility = View.GONE
                            binding.tvAccWarning.visibility = View.GONE
                            RemoteNotificationHelper.showConnectedNotification(this@MainActivity, n.tvModel)
                            connectDialog?.dismiss()
                        }
                        compConnected -> {
                            val c = comp as ConnectionStatus.Connected
                            PhonePrefs.saveTvEntry(this@MainActivity, c.tvName, c.ip, c.pin)
                            binding.tvConnTitle.text = "● ${c.tvName}"
                            binding.tvConnTitle.setTextColor(ContextCompat.getColor(this@MainActivity, R.color.status_ok))
                            val nativeTxt = when {
                                c.accessibilityEnabled -> "Пульт: ОК (Служба ТВ)"
                                native is NativeRemoteState.Connecting -> "подключение пульта..."
                                native is NativeRemoteState.NeedsPairing -> "нужно спаривание пульта"
                                native is NativeRemoteState.Disconnected -> "переподключение пульта..."
                                else -> "нужно спарить пульт"
                            }
                            binding.tvConnSub.text = "${c.ip} · Файлы/Экран: ОК · $nativeTxt"
                            binding.btnConnectTop.text = "Сменить"

                            // Show pairing banner whenever native Google TV Remote (v1/v2) is available so user gets 100% hardware D-Pad/OK!
                            val showPairBanner = native is NativeRemoteState.NeedsPairing ||
                                native is NativeRemoteState.PairingCodeShown
                            binding.bannerNativePair.visibility = if (showPairBanner) View.VISIBLE else View.GONE
                            binding.tvAccWarning.visibility =
                                if (!showPairBanner && !c.accessibilityEnabled && native !is NativeRemoteState.Disconnected) View.VISIBLE else View.GONE
                            RemoteNotificationHelper.showConnectedNotification(this@MainActivity, c.tvName)
                            connectDialog?.dismiss()
                        }
                        native is NativeRemoteState.NeedsPairing -> {
                            binding.tvConnTitle.text = "● Android TV найден"
                            binding.tvConnTitle.setTextColor(ContextCompat.getColor(this@MainActivity, R.color.accent_blue))
                            binding.tvConnSub.text = "${native.ip} · Нажмите «Спарить» для подключения пульта"
                            binding.btnConnectTop.text = "Подключить"
                            binding.bannerNativePair.visibility = View.VISIBLE
                            binding.tvAccWarning.visibility = View.GONE
                        }
                        comp is ConnectionStatus.Connecting || native is NativeRemoteState.Connecting -> {
                            val ip = (comp as? ConnectionStatus.Connecting)?.ip
                                ?: (native as? NativeRemoteState.Connecting)?.ip
                                ?: ""
                            binding.tvConnTitle.text = "● Подключение..."
                            binding.tvConnTitle.setTextColor(ContextCompat.getColor(this@MainActivity, R.color.status_warn))
                            binding.tvConnSub.text = "Соединение с $ip..."
                            binding.btnConnectTop.text = "Отмена"
                            binding.bannerNativePair.visibility = View.GONE
                            binding.tvAccWarning.visibility = View.GONE
                        }
                        comp is ConnectionStatus.Error -> {
                            binding.tvConnTitle.text = "● Ошибка подключения"
                            binding.tvConnTitle.setTextColor(ContextCompat.getColor(this@MainActivity, R.color.status_err))
                            binding.tvConnSub.text = comp.message
                            binding.btnConnectTop.text = "Подключить"
                            binding.bannerNativePair.visibility = View.GONE
                            binding.tvAccWarning.visibility = View.GONE
                        }
                        else -> {
                            binding.tvConnTitle.text = "● Не подключено"
                            binding.tvConnTitle.setTextColor(ContextCompat.getColor(this@MainActivity, R.color.text_secondary))
                            binding.tvConnSub.text = "Нажмите «Подключить» для поиска Android TV по Wi-Fi"
                            binding.btnConnectTop.text = "Подключить"
                            binding.bannerNativePair.visibility = View.GONE
                            binding.tvAccWarning.visibility = View.GONE
                            RemoteNotificationHelper.cancel(this@MainActivity)
                        }
                    }
                }
            }
        }
    }

    fun startNativeTvPairing(ip: String) {
        Toast.makeText(this, "Запрос кода спаривания на экране Android TV...", Toast.LENGTH_SHORT).show()
        lifecycleScope.launch {
            val res = AtvRemoteV2Client.startPairing(applicationContext, ip)
            if (res.isSuccess) {
                showNativePairCodeDialog(ip)
            } else {
                val msg = res.exceptionOrNull()?.localizedMessage ?: "Не удалось начать спаривание"
                Toast.makeText(this@MainActivity, "Спаривание недоступно: $msg", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun showNativePairCodeDialog(ip: String) {
        pairDialog?.dismiss()
        val pb = DialogAtvPairBinding.inflate(layoutInflater)
        val isV1 = AtvRemoteV2Client.activePairingProtocol == 1
        val pinLen = if (isV1) 4 else 6
        pb.etAtvPairCode.filters = arrayOf(android.text.InputFilter.LengthFilter(pinLen))
        pb.etAtvPairCode.hint = if (isV1) "Например: A4F2" else "Например: A3F19C"
        pb.tvPairInfo.text =
            "На экране телевизора ($ip) появился $pinLen-значный код (цифры и буквы A–F). Введите его ниже — кнопки пульта (вверх/вниз/влево/вправо/OK) заработают на аппаратном уровне во всех приложениях!"

        val dlg = AlertDialog.Builder(this)
            .setView(pb.root)
            .setCancelable(false)
            .create()

        pb.btnPairCancel.setOnClickListener {
            AtvRemoteV2Client.cancelPairing()
            dlg.dismiss()
        }

        pb.btnPairConfirm.setOnClickListener {
            val code = pb.etAtvPairCode.text?.toString()?.trim().orEmpty()
            pb.tvPairError.visibility = View.GONE
            pb.btnPairConfirm.isEnabled = false
            pb.btnPairConfirm.text = "Проверка..."

            lifecycleScope.launch {
                val res = AtvRemoteV2Client.finishPairing(applicationContext, code)
                if (res.isSuccess) {
                    Toast.makeText(
                        this@MainActivity,
                        "Пульт Android TV успешно спарен!",
                        Toast.LENGTH_LONG
                    ).show()
                    dlg.dismiss()
                } else {
                    pb.btnPairConfirm.isEnabled = true
                    pb.btnPairConfirm.text = "Подтвердить код"
                    pb.tvPairError.text = res.exceptionOrNull()?.message ?: "Неверный код"
                    pb.tvPairError.visibility = View.VISIBLE
                }
            }
        }

        pairDialog = dlg
        dlg.show()
        pb.etAtvPairCode.requestFocus()
    }

    fun openConnectDialog() {
        connectDialog?.dismiss()
        val dialogBinding = DialogConnectBinding.inflate(layoutInflater)
        dialogBinding.etIp.setText(PhonePrefs.getLastIp(this))
        dialogBinding.etPin.setText(PhonePrefs.getLastPin(this))

        val adapter = DiscoveredTvAdapter { tv ->
            dialogBinding.etIp.setText(tv.ip)
            val savedPin = PhonePrefs.getPinForIp(this, tv.ip)
            if (savedPin.isNotBlank()) {
                dialogBinding.etPin.setText(savedPin)
            }
            if (!tv.hasCompanion) {
                // Found via mDNS Android TV Remote v2 only
                TvClient.connect(this, tv.ip, savedPin, tv.tcpPort, alsoConnectNative = true)
            } else if (!tv.pinRequired) {
                TvClient.connect(this, tv.ip, "", tv.tcpPort, alsoConnectNative = true)
            } else if (dialogBinding.etPin.text?.length == 4) {
                TvClient.connect(this, tv.ip, dialogBinding.etPin.text.toString(), tv.tcpPort, alsoConnectNative = true)
            } else {
                dialogBinding.etPin.requestFocus()
                Toast.makeText(this, "Введите 4-значный PIN с экрана RemoteTV-TV (или нажмите Подключиться для пульта)", Toast.LENGTH_SHORT).show()
            }
        }
        dialogBinding.rvDiscovered.layoutManager = LinearLayoutManager(this)
        dialogBinding.rvDiscovered.adapter = adapter

        dialogBinding.btnScanQr.setOnClickListener {
            val opts = ScanOptions().apply {
                setDesiredBarcodeFormats(ScanOptions.QR_CODE)
                setPrompt("Наведите камеру на QR-код на экране Android TV")
                setBeepEnabled(false)
                setOrientationLocked(true)
            }
            qrScanLauncher.launch(opts)
        }

        dialogBinding.btnRescan.setOnClickListener {
            dialogBinding.tvScanStatus.text = "Сканирование Wi-Fi сети (mDNS + RemoteTV)..."
            TvClient.scanForTvs(applicationContext)
        }

        dialogBinding.btnDisconnectDialog.setOnClickListener {
            TvClient.disconnect()
            connectDialog?.dismiss()
        }

        dialogBinding.btnConnectDialog.setOnClickListener {
            val ip = dialogBinding.etIp.text?.toString()?.trim().orEmpty()
            val pin = dialogBinding.etPin.text?.toString()?.trim().orEmpty()
            if (ip.isEmpty()) {
                Toast.makeText(this, "Введите IP-адрес Android TV", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            TvClient.connect(this, ip, pin, alsoConnectNative = true)
        }

        val dlg = AlertDialog.Builder(this)
            .setView(dialogBinding.root)
            .create()

        dlg.setOnDismissListener {
            scanCollectorJob?.cancel()
            scanCollectorJob = null
            TvClient.stopNsdDiscovery()
        }

        connectDialog = dlg
        dlg.show()

        // Pre-populate discovered list with saved TVs for instant multi-TV switching
        val savedAsDiscovered = PhonePrefs.getSavedTvs(this).map {
            DiscoveredTv(
                name = "${it.name} (сохранён)",
                ip = it.ip,
                pinRequired = it.pin.isNotBlank(),
                hasCompanion = true,
                hasNativeRemote = PhonePrefs.isPairedForIp(this, it.ip)
            )
        }
        adapter.submit(savedAsDiscovered)

        scanCollectorJob?.cancel()
        scanCollectorJob = lifecycleScope.launch {
            TvClient.discoveredTvs.collect { list ->
                val merged = LinkedHashMap<String, DiscoveredTv>()
                for (s in savedAsDiscovered) merged[s.ip] = s
                for (d in list) merged[d.ip] = d
                val all = merged.values.toList()
                adapter.submit(all)
                dialogBinding.tvScanStatus.text = if (all.isEmpty()) {
                    "Поиск Android TV в Wi-Fi... Убедитесь, что смартфон и ТВ в одной сети, или введите IP вручную."
                } else {
                    "Доступно устройств Android TV: ${all.size} (нажмите для подключения)"
                }
            }
        }
        TvClient.scanForTvs(applicationContext)
    }

    private class DiscoveredTvAdapter(
        private val onSelect: (DiscoveredTv) -> Unit
    ) : RecyclerView.Adapter<DiscoveredTvAdapter.VH>() {

        private val items = mutableListOf<DiscoveredTv>()

        fun submit(list: List<DiscoveredTv>) {
            items.clear()
            items.addAll(list)
            notifyDataSetChanged()
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val b = ItemDiscoveredTvBinding.inflate(LayoutInflater.from(parent.context), parent, false)
            return VH(b)
        }

        override fun onBindViewHolder(holder: VH, position: Int) {
            val tv = items[position]
            holder.binding.tvDiscoveredName.text = tv.name
            holder.binding.tvDiscoveredIp.text = tv.ip
            holder.binding.tvDiscoveredPinTag.text = when {
                tv.hasCompanion && tv.hasNativeRemote -> "★ Пульт + Файлы"
                tv.hasNativeRemote -> "📺 Пульт TV v2"
                tv.pinRequired -> "🔒 PIN"
                else -> "🔓 Без PIN"
            }
            holder.binding.root.setOnClickListener { onSelect(tv) }
        }

        override fun getItemCount(): Int = items.size

        class VH(val binding: ItemDiscoveredTvBinding) : RecyclerView.ViewHolder(binding.root)
    }
}
