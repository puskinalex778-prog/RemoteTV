package com.tvlink.phone

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.SeekBar
import android.widget.Toast
import androidx.fragment.app.Fragment
import com.tvlink.phone.databinding.FragmentTouchpadBinding
import java.util.Locale
import kotlin.math.abs

class TouchpadFragment : Fragment(), SensorEventListener {

    private var _binding: FragmentTouchpadBinding? = null
    private val binding get() = _binding!!

    private var sensorManager: SensorManager? = null
    private var gyroSensor: Sensor? = null
    private var airMouseEnabled = false
    private var lastGyroSendMs = 0L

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

        sensorManager = requireContext().getSystemService(Context.SENSOR_SERVICE) as SensorManager
        gyroSensor = sensorManager?.getDefaultSensor(Sensor.TYPE_GYROSCOPE)

        val savedSens = PhonePrefs.getSensitivity(requireContext())
        binding.touchpadView.sensitivity = savedSens
        binding.seekSensitivity.progress = ((savedSens - 0.5f) * 10f).toInt().coerceIn(0, 40)
        binding.tvSensitivity.text = String.format(Locale.US, "Скорость курсора: %.1fx", savedSens)

        binding.btnAirMouse.setOnClickListener {
            if (!airMouseEnabled) {
                if (!ensureConnected()) return@setOnClickListener
                if (gyroSensor == null) {
                    Toast.makeText(
                        requireContext(),
                        "В этом смартфоне нет гироскопа — используйте тачпад ниже",
                        Toast.LENGTH_LONG
                    ).show()
                    return@setOnClickListener
                }
                enableAirMouse(true)
            } else {
                enableAirMouse(false)
            }
        }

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
            enableAirMouse(false)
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

    private fun enableAirMouse(enable: Boolean) {
        airMouseEnabled = enable
        if (enable && gyroSensor != null) {
            sensorManager?.registerListener(this, gyroSensor, SensorManager.SENSOR_DELAY_GAME)
            binding.btnAirMouse.setBackgroundResource(R.drawable.bg_accent_btn)
            binding.btnAirMouse.setTextColor(0xFFFFFFFF.toInt())
            binding.btnAirMouse.text = "🪄 Аэромышь АКТИВНА — водите телефоном в воздухе!"
        } else {
            sensorManager?.unregisterListener(this)
            if (_binding != null) {
                binding.btnAirMouse.setBackgroundResource(R.drawable.bg_round_btn)
                binding.btnAirMouse.setTextColor(requireContext().getColor(R.color.accent_blue))
                binding.btnAirMouse.text = "🪄 Аэромышь (Гироскоп): Выкл — нажмите для управления взмахом"
            }
        }
    }

    override fun onSensorChanged(event: SensorEvent?) {
        if (!airMouseEnabled || event?.sensor?.type != Sensor.TYPE_GYROSCOPE) return
        if (!TvClient.isConnected()) return

        val now = System.currentTimeMillis()
        if (now - lastGyroSendMs < 20L) return

        val rx = event.values[0] // pitch (up/down)
        val ry = event.values[1] // roll/yaw depending on tilt
        val rz = event.values[2] // yaw when held flat like remote

        val rawDx = -(rz * 0.72f + ry * 0.68f)
        val rawDy = -rx

        val deadzone = 0.045f
        val sens = binding.touchpadView.sensitivity
        val dx = if (abs(rawDx) > deadzone) rawDx * 22f * sens else 0f
        val dy = if (abs(rawDy) > deadzone) rawDy * 24f * sens else 0f

        if (abs(dx) >= 1f || abs(dy) >= 1f) {
            lastGyroSendMs = now
            TvClient.moveMouse(dx, dy)
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}

    private fun ensureConnected(): Boolean {
        if (!TvClient.isConnected()) {
            Toast.makeText(requireContext(), "Сначала подключитесь к RemoteTV-TV на телевизоре", Toast.LENGTH_SHORT).show()
            (activity as? MainActivity)?.openConnectDialog()
            return false
        }
        return true
    }

    override fun onPause() {
        super.onPause()
        if (airMouseEnabled) {
            enableAirMouse(false)
        }
    }

    override fun onDestroyView() {
        sensorManager?.unregisterListener(this)
        super.onDestroyView()
        _binding = null
    }
}
