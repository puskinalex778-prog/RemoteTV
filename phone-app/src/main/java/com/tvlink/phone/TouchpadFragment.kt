package com.tvlink.phone

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.SeekBar
import android.widget.Toast
import androidx.fragment.app.Fragment
import com.tvlink.phone.databinding.FragmentTouchpadBinding
import java.util.Locale

class TouchpadFragment : Fragment() {

    private var _binding: FragmentTouchpadBinding? = null
    private val binding get() = _binding!!

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragmentTouchpadBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        val savedSens = PhonePrefs.getSensitivity(requireContext())
        binding.touchpadView.sensitivity = savedSens
        binding.seekSensitivity.progress = ((savedSens - 0.5f) * 10f).toInt().coerceIn(0, 40)
        binding.tvSensitivity.text = String.format(Locale.US, "Скорость курсора: %.1fx", savedSens)

        binding.touchpadView.onMove = { dx, dy ->
            if (TvClient.isConnected()) {
                TvClient.moveMouse(dx, dy)
            }
        }

        binding.touchpadView.onClick = { longClick ->
            if (ensureConnected()) {
                TvClient.clickMouse(longClick)
            }
        }

        binding.touchpadView.onScroll = { dy ->
            if (TvClient.isConnected()) {
                TvClient.scrollMouse(dy)
            }
        }

        binding.btnLeftClick.setOnClickListener {
            if (ensureConnected()) TvClient.clickMouse(longClick = false)
        }

        binding.btnLongClick.setOnClickListener {
            if (ensureConnected()) TvClient.clickMouse(longClick = true)
        }

        binding.btnMouseBack.setOnClickListener {
            if (ensureConnected()) TvClient.sendKey("BACK")
        }

        binding.btnHideCursor.setOnClickListener {
            if (TvClient.isConnected()) TvClient.hideMouse()
        }

        binding.btnScrollUp.setOnClickListener {
            if (ensureConnected()) TvClient.scrollMouse(350f)
        }

        binding.btnScrollDown.setOnClickListener {
            if (ensureConnected()) TvClient.scrollMouse(-350f)
        }

        binding.seekSensitivity.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                val sens = 0.5f + progress / 10f
                binding.touchpadView.sensitivity = sens
                binding.tvSensitivity.text = String.format(Locale.US, "Скорость курсора: %.1fx", sens)
                if (fromUser) {
                    PhonePrefs.setSensitivity(requireContext(), sens)
                }
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })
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
}
