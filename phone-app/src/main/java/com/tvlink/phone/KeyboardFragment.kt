package com.tvlink.phone

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.fragment.app.Fragment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.tvlink.phone.databinding.FragmentKeyboardBinding
import com.tvlink.phone.databinding.ItemHistoryChipBinding
import kotlinx.coroutines.launch

class KeyboardFragment : Fragment() {

    private var _binding: FragmentKeyboardBinding? = null
    private val binding get() = _binding!!

    private lateinit var historyAdapter: HistoryAdapter
    private var suppressWatcher = false
    private var previousLiveText = ""

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragmentKeyboardBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        historyAdapter = HistoryAdapter { text ->
            binding.etMainText.setText(text)
            binding.etMainText.setSelection(text.length)
            if (TvClient.isAnyRemoteConnected()) {
                TvClient.sendText(text, mode = "APPEND", submit = false)
                Toast.makeText(requireContext(), "Отправлено на ТВ", Toast.LENGTH_SHORT).show()
            }
        }
        binding.rvHistory.layoutManager = LinearLayoutManager(requireContext())
        binding.rvHistory.adapter = historyAdapter
        refreshHistory()

        binding.etMainText.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                if (suppressWatcher || !binding.switchLiveTyping.isChecked) {
                    previousLiveText = s?.toString() ?: ""
                    return
                }
                val current = s?.toString() ?: ""
                if (TvClient.isAnyRemoteConnected()) {
                    if (current.length > previousLiveText.length && current.startsWith(previousLiveText)) {
                        val added = current.substring(previousLiveText.length)
                        TvClient.sendText(added, mode = "APPEND", submit = false)
                    } else if (current.length < previousLiveText.length && previousLiveText.startsWith(current)) {
                        val removed = previousLiveText.length - current.length
                        repeat(removed) { TvClient.sendKey("DEL") }
                    } else {
                        TvClient.sendText(current, mode = "REPLACE", submit = false)
                    }
                }
                previousLiveText = current
            }
        })

        binding.switchLiveTyping.setOnCheckedChangeListener { _, checked ->
            previousLiveText = binding.etMainText.text?.toString() ?: ""
            if (checked) {
                Toast.makeText(requireContext(), "Живой ввод включён — символы идут на ТВ сразу", Toast.LENGTH_SHORT).show()
            }
        }

        binding.btnSendText.setOnClickListener {
            sendFromInput(mode = "APPEND", submit = false)
        }

        binding.btnSendAndSearch.setOnClickListener {
            sendFromInput(mode = "APPEND", submit = true)
        }

        binding.btnReplaceText.setOnClickListener {
            sendFromInput(mode = "REPLACE", submit = false)
        }

        binding.btnBackspace.setOnClickListener {
            if (ensureConnected()) TvClient.sendKey("DEL")
        }

        binding.btnClearTvField.setOnClickListener {
            if (ensureConnected()) {
                TvClient.sendKey("CLEAR")
                suppressWatcher = true
                binding.etMainText.setText("")
                previousLiveText = ""
                suppressWatcher = false
            }
        }

        binding.btnEnterKey.setOnClickListener {
            if (ensureConnected()) TvClient.sendKey("ENTER")
        }

        binding.btnPastePhoneToTv.setOnClickListener {
            if (!ensureConnected()) return@setOnClickListener
            val text = readPhoneClipboard()
            if (text.isEmpty()) {
                Toast.makeText(requireContext(), "Буфер обмена телефона пуст", Toast.LENGTH_SHORT).show()
            } else {
                TvClient.setTvClipboard(text, paste = true)
                PhonePrefs.addHistory(requireContext(), text)
                refreshHistory()
                Toast.makeText(requireContext(), "Вставлено на Android TV", Toast.LENGTH_SHORT).show()
            }
        }

        binding.btnCopyPhoneToTvClip.setOnClickListener {
            if (!ensureConnected()) return@setOnClickListener
            val text = readPhoneClipboard().ifBlank { binding.etMainText.text?.toString().orEmpty() }
            if (text.isEmpty()) {
                Toast.makeText(requireContext(), "Нет текста в буфере телефона", Toast.LENGTH_SHORT).show()
            } else {
                TvClient.setTvClipboard(text, paste = false)
                Toast.makeText(requireContext(), "Скопировано в буфер Android TV", Toast.LENGTH_SHORT).show()
            }
        }

        binding.btnGetTvClip.setOnClickListener {
            if (!ensureConnected()) return@setOnClickListener
            TvClient.requestTvClipboard()
        }

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                TvClient.tvClipboard.collect { tvClip ->
                    if (tvClip.isEmpty()) {
                        binding.tvClipPreview.text = "Буфер обмена Android TV пуст"
                    } else {
                        binding.tvClipPreview.text = "С ТВ: $tvClip"
                        val cm = requireContext().getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        cm.setPrimaryClip(ClipData.newPlainText("TV-Link", tvClip))
                        Toast.makeText(requireContext(), "Буфер ТВ скопирован в телефон!", Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }
    }

    private fun sendFromInput(mode: String, submit: Boolean) {
        if (!ensureConnected()) return
        val text = binding.etMainText.text?.toString() ?: ""
        if (text.isEmpty() && mode != "REPLACE") {
            Toast.makeText(requireContext(), "Введите текст", Toast.LENGTH_SHORT).show()
            return
        }
        TvClient.sendText(text, mode = mode, submit = submit)
        if (text.isNotBlank()) {
            PhonePrefs.addHistory(requireContext(), text)
            refreshHistory()
        }
        suppressWatcher = true
        binding.etMainText.setText("")
        previousLiveText = ""
        suppressWatcher = false
        Toast.makeText(requireContext(), "Отправлено на ТВ", Toast.LENGTH_SHORT).show()
    }

    private fun readPhoneClipboard(): String {
        val cm = requireContext().getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        return cm.primaryClip?.takeIf { it.itemCount > 0 }
            ?.getItemAt(0)
            ?.coerceToText(requireContext())
            ?.toString()
            .orEmpty()
    }

    private fun refreshHistory() {
        historyAdapter.submit(PhonePrefs.getHistory(requireContext()))
    }

    private fun ensureConnected(): Boolean {
        if (!TvClient.isAnyRemoteConnected()) {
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

    private class HistoryAdapter(
        private val onClick: (String) -> Unit
    ) : RecyclerView.Adapter<HistoryAdapter.VH>() {

        private val items = mutableListOf<String>()

        fun submit(list: List<String>) {
            items.clear()
            items.addAll(list)
            notifyDataSetChanged()
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val b = ItemHistoryChipBinding.inflate(LayoutInflater.from(parent.context), parent, false)
            return VH(b)
        }

        override fun onBindViewHolder(holder: VH, position: Int) {
            val txt = items[position]
            holder.binding.tvHistoryItem.text = txt
            holder.binding.tvHistoryItem.setOnClickListener { onClick(txt) }
        }

        override fun getItemCount(): Int = items.size

        class VH(val binding: ItemHistoryChipBinding) : RecyclerView.ViewHolder(binding.root)
    }
}
