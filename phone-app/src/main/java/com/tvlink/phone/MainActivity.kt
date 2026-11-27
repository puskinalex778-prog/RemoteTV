package com.tvlink.phone

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.tvlink.phone.databinding.ActivityMainBinding
import com.tvlink.phone.databinding.DialogConnectBinding
import com.tvlink.phone.databinding.ItemDiscoveredTvBinding
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private var connectDialog: AlertDialog? = null
    private var scanCollectorJob: Job? = null
    private val pendingShareUris = mutableListOf<Uri>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        setupNavigation(savedInstanceState == null)
        setupTopBar()
        observeConnection()

        // Try auto-connecting to last known TV
        val lastIp = PhonePrefs.getLastIp(this)
        if (lastIp.isNotBlank() && !TvClient.isConnected()) {
            TvClient.connect(this, lastIp, PhonePrefs.getPinForIp(this, lastIp))
        }

        handleIncomingShareIntent(intent)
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
            if (streamUri != null) {
                pendingShareUris.add(streamUri)
                binding.bottomNav.selectedItemId = R.id.nav_files
                if (!TvClient.isConnected()) {
                    Toast.makeText(this, "Подключитесь к ТВ для отправки файла", Toast.LENGTH_LONG).show()
                    openConnectDialog()
                }
            } else if (!sharedText.isNullOrBlank()) {
                if (TvClient.isConnected()) {
                    TvClient.setTvClipboard(sharedText, paste = true)
                    PhonePrefs.addHistory(this, sharedText)
                    Toast.makeText(this, "Текст/ссылка отправлены на Android TV", Toast.LENGTH_LONG).show()
                } else {
                    Toast.makeText(this, "Подключитесь к ТВ для передачи текста", Toast.LENGTH_LONG).show()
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
        binding.tvAccWarning.setOnClickListener {
            TvClient.refreshStatus()
            Toast.makeText(
                this,
                "Откройте TV-Link ТВ на телевизоре и включите «Службу управления (Спец. возможности)»",
                Toast.LENGTH_LONG
            ).show()
        }
    }

    private fun observeConnection() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                TvClient.connectionStatus.collect { status ->
                    when (status) {
                        is ConnectionStatus.Disconnected -> {
                            binding.tvConnTitle.text = "● Не подключено"
                            binding.tvConnTitle.setTextColor(ContextCompat.getColor(this@MainActivity, R.color.text_secondary))
                            binding.tvConnSub.text = "Нажмите «Подключить» для поиска Android TV по Wi-Fi"
                            binding.btnConnectTop.text = "Подключить"
                            binding.tvAccWarning.visibility = View.GONE
                        }
                        is ConnectionStatus.Connecting -> {
                            binding.tvConnTitle.text = "● Подключение..."
                            binding.tvConnTitle.setTextColor(ContextCompat.getColor(this@MainActivity, R.color.status_warn))
                            binding.tvConnSub.text = "Соединение с ${status.ip}..."
                            binding.btnConnectTop.text = "Отмена"
                            binding.tvAccWarning.visibility = View.GONE
                        }
                        is ConnectionStatus.Connected -> {
                            binding.tvConnTitle.text = "● ${status.tvName}"
                            binding.tvConnTitle.setTextColor(ContextCompat.getColor(this@MainActivity, R.color.status_ok))
                            binding.tvConnSub.text = "Wi-Fi: ${status.ip} · Подключено"
                            binding.btnConnectTop.text = "Сменить"
                            binding.tvAccWarning.visibility =
                                if (status.accessibilityEnabled) View.GONE else View.VISIBLE
                            connectDialog?.dismiss()
                        }
                        is ConnectionStatus.Error -> {
                            binding.tvConnTitle.text = "● Ошибка подключения"
                            binding.tvConnTitle.setTextColor(ContextCompat.getColor(this@MainActivity, R.color.status_err))
                            binding.tvConnSub.text = status.message
                            binding.btnConnectTop.text = "Подключить"
                            binding.tvAccWarning.visibility = View.GONE
                        }
                    }
                }
            }
        }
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
            if (!tv.pinRequired) {
                TvClient.connect(this, tv.ip, "", tv.tcpPort)
            } else if (dialogBinding.etPin.text?.length == 4) {
                TvClient.connect(this, tv.ip, dialogBinding.etPin.text.toString(), tv.tcpPort)
            } else {
                dialogBinding.etPin.requestFocus()
                Toast.makeText(this, "Введите 4-значный PIN с экрана Android TV", Toast.LENGTH_SHORT).show()
            }
        }
        dialogBinding.rvDiscovered.layoutManager = LinearLayoutManager(this)
        dialogBinding.rvDiscovered.adapter = adapter

        dialogBinding.btnRescan.setOnClickListener {
            dialogBinding.tvScanStatus.text = "Сканирование Wi-Fi сети..."
            TvClient.scanForTvs()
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
            TvClient.connect(this, ip, pin)
        }

        val dlg = AlertDialog.Builder(this)
            .setView(dialogBinding.root)
            .create()

        dlg.setOnDismissListener {
            scanCollectorJob?.cancel()
            scanCollectorJob = null
        }

        connectDialog = dlg
        dlg.show()

        scanCollectorJob?.cancel()
        scanCollectorJob = lifecycleScope.launch {
            TvClient.discoveredTvs.collect { list ->
                adapter.submit(list)
                dialogBinding.tvScanStatus.text = if (list.isEmpty()) {
                    "Устройства TV-Link пока не найдены. Убедитесь, что TV-Link ТВ запущен в той же сети Wi-Fi, или введите IP вручную."
                } else {
                    "Найдено устройств Android TV: ${list.size} (нажмите для подключения)"
                }
            }
        }
        TvClient.scanForTvs()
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
            holder.binding.tvDiscoveredIp.text = "${tv.ip}:${tv.tcpPort}"
            holder.binding.tvDiscoveredPinTag.text = if (tv.pinRequired) "🔒 PIN" else "🔓 Без PIN"
            holder.binding.root.setOnClickListener { onSelect(tv) }
        }

        override fun getItemCount(): Int = items.size

        class VH(val binding: ItemDiscoveredTvBinding) : RecyclerView.ViewHolder(binding.root)
    }
}
