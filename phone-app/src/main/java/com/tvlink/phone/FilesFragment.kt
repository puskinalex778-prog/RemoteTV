package com.tvlink.phone

import android.net.Uri
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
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

    private val pickFilesLauncher = registerForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments()
    ) { uris: List<Uri> ->
        if (uris.isNotEmpty()) {
            uploadUris(uris)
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
                                uploadUris(pending)
                            }
                        } else {
                            filesAdapter.submit(emptyList())
                            binding.tvRemoteFilesEmpty.visibility = View.VISIBLE
                            binding.tvRemoteFilesEmpty.text = "Подключитесь к Android TV, чтобы передавать и скачивать файлы."
                        }
                    }
                }
            }
        }
    }

    fun uploadUris(uris: List<Uri>) {
        if (!ensureConnected()) return
        viewLifecycleOwner.lifecycleScope.launch {
            var okCount = 0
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
            val res = TvClient.downloadFileToPhone(requireContext(), item)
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
            Toast.makeText(requireContext(), "Сначала подключитесь к Android TV", Toast.LENGTH_SHORT).show()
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
