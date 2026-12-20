package com.tvlink.phone

import android.Manifest
import android.content.ClipboardManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Bundle
import android.view.HapticFeedbackConstants
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import com.tvlink.phone.databinding.FragmentRemoteBinding

class RemoteFragment : Fragment() {

    private var _binding: FragmentRemoteBinding? = null
    private val binding get() = _binding!!

    private val audioPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            toggleVoiceSearch()
        } else {
            Toast.makeText(requireContext(), "Нужен доступ к микрофону для голосового поиска", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragmentRemoteBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        fun bindKey(button: View, key: String) {
            button.setOnClickListener {
                it.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                if (!ensureConnected()) return@setOnClickListener
                TvClient.sendKey(key)
            }
        }

        bindKey(binding.btnUp, "UP")
        bindKey(binding.btnDown, "DOWN")
        bindKey(binding.btnLeft, "LEFT")
        bindKey(binding.btnRight, "RIGHT")
        bindKey(binding.btnOk, "OK")
        bindKey(binding.btnBack, "BACK")
        bindKey(binding.btnHome, "HOME")
        bindKey(binding.btnRecents, "RECENTS")
        bindKey(binding.btnMenu, "MENU")
        bindKey(binding.btnPower, "POWER")
        bindKey(binding.btnMute, "MUTE")
        bindKey(binding.btnVolDown, "VOL_DOWN")
        bindKey(binding.btnVolUp, "VOL_UP")
        bindKey(binding.btnChDown, "CH_DOWN")
        bindKey(binding.btnChUp, "CH_UP")
        bindKey(binding.btnPrev, "PREV")
        bindKey(binding.btnPlayPause, "PLAY_PAUSE")
        bindKey(binding.btnNext, "NEXT")

        // Numpad 0-9, Info, Guide
        bindKey(binding.btnNum0, "0")
        bindKey(binding.btnNum1, "1")
        bindKey(binding.btnNum2, "2")
        bindKey(binding.btnNum3, "3")
        bindKey(binding.btnNum4, "4")
        bindKey(binding.btnNum5, "5")
        bindKey(binding.btnNum6, "6")
        bindKey(binding.btnNum7, "7")
        bindKey(binding.btnNum8, "8")
        bindKey(binding.btnNum9, "9")
        bindKey(binding.btnInfo, "INFO")
        bindKey(binding.btnGuide, "GUIDE")

        binding.btnToggleNumpad.setOnClickListener {
            val show = binding.layoutNumpad.visibility != View.VISIBLE
            binding.layoutNumpad.visibility = if (show) View.VISIBLE else View.GONE
            binding.btnToggleNumpad.text = if (show) "▲123" else "123"
        }

        binding.btnVoiceSearch.setOnClickListener {
            if (!ensureConnected()) return@setOnClickListener
            if (!AtvRemoteV2Client.isConnected()) {
                Toast.makeText(
                    requireContext(),
                    "Для голосового поиска спарьте системный пульт Android TV (синяя плашка сверху)",
                    Toast.LENGTH_LONG
                ).show()
                return@setOnClickListener
            }
            if (ContextCompat.checkSelfPermission(requireContext(), Manifest.permission.RECORD_AUDIO)
                != PackageManager.PERMISSION_GRANTED
            ) {
                audioPermLauncher.launch(Manifest.permission.RECORD_AUDIO)
            } else {
                toggleVoiceSearch()
            }
        }

        val sendQuickText = {
            if (ensureConnected()) {
                val txt = binding.etQuickText.text?.toString() ?: ""
                if (txt.isNotEmpty()) {
                    TvClient.sendText(txt, mode = "APPEND", submit = true)
                    PhonePrefs.addHistory(requireContext(), txt)
                    binding.etQuickText.setText("")
                    Toast.makeText(requireContext(), "Отправлено на ТВ", Toast.LENGTH_SHORT).show()
                }
            }
        }

        binding.btnQuickSend.setOnClickListener { sendQuickText() }
        binding.etQuickText.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEND || actionId == EditorInfo.IME_ACTION_DONE) {
                sendQuickText()
                true
            } else {
                false
            }
        }

        binding.btnQuickPaste.setOnClickListener {
            if (!ensureConnected()) return@setOnClickListener
            val cm = requireContext().getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            val clipText = cm.primaryClip?.takeIf { it.itemCount > 0 }
                ?.getItemAt(0)
                ?.coerceToText(requireContext())
                ?.toString()
                .orEmpty()
            if (clipText.isEmpty()) {
                Toast.makeText(requireContext(), "Буфер обмена телефона пуст", Toast.LENGTH_SHORT).show()
            } else {
                TvClient.setTvClipboard(clipText, paste = true)
                PhonePrefs.addHistory(requireContext(), clipText)
                Toast.makeText(requireContext(), "Вставлено на ТВ из буфера", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun toggleVoiceSearch() {
        if (VoiceSearchManager.isRecording()) {
            VoiceSearchManager.stop()
            binding.btnVoiceSearch.text = "🎙"
            return
        }
        VoiceSearchManager.start { active, message ->
            if (_binding == null) return@start
            binding.btnVoiceSearch.text = if (active) "⏹" else "🎙"
            if (message.isNotBlank()) {
                Toast.makeText(requireContext(), message, Toast.LENGTH_SHORT).show()
            }
        }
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
        VoiceSearchManager.stop()
        super.onDestroyView()
        _binding = null
    }
}
