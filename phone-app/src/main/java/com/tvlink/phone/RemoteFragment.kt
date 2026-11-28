package com.tvlink.phone

import android.content.ClipboardManager
import android.content.Context
import android.os.Bundle
import android.view.HapticFeedbackConstants
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.Toast
import androidx.fragment.app.Fragment
import com.tvlink.phone.databinding.FragmentRemoteBinding

class RemoteFragment : Fragment() {

    private var _binding: FragmentRemoteBinding? = null
    private val binding get() = _binding!!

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
        bindKey(binding.btnPrev, "PREV")
        bindKey(binding.btnPlayPause, "PLAY_PAUSE")
        bindKey(binding.btnNext, "NEXT")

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
}
