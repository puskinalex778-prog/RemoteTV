package com.tvlink.phone

import android.Manifest
import android.annotation.SuppressLint
import android.content.ClipboardManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.HapticFeedbackConstants
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.widget.AppCompatButton
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.tvlink.phone.databinding.DialogGamepadBinding
import com.tvlink.phone.databinding.FragmentRemoteBinding
import kotlinx.coroutines.launch

class RemoteFragment : Fragment() {

    private var _binding: FragmentRemoteBinding? = null
    private val binding get() = _binding!!

    private val repeatHandler = Handler(Looper.getMainLooper())
    private var activeRepeatRunnable: Runnable? = null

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

    @SuppressLint("ClickableViewAccessibility")
    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        fun bindKey(button: View, key: String) {
            button.setOnClickListener {
                it.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                if (!ensureConnected()) return@setOnClickListener
                TvClient.sendKey(key)
            }
        }

        // Repeatable press-and-hold keys for fast scrolling and volume adjustment
        fun bindRepeatKey(button: View, key: String) {
            button.setOnTouchListener { v, event ->
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        v.isPressed = true
                        v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                        if (!ensureConnected()) return@setOnTouchListener true
                        TvClient.sendKey(key)
                        stopRepeat()
                        val runnable = object : Runnable {
                            override fun run() {
                                if (TvClient.isAnyRemoteConnected()) {
                                    TvClient.sendKey(key)
                                    repeatHandler.postDelayed(this, 130L)
                                }
                            }
                        }
                        activeRepeatRunnable = runnable
                        repeatHandler.postDelayed(runnable, 420L)
                        true
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        v.isPressed = false
                        stopRepeat()
                        true
                    }
                    else -> false
                }
            }
        }

        bindRepeatKey(binding.btnUp, "UP")
        bindRepeatKey(binding.btnDown, "DOWN")
        bindRepeatKey(binding.btnLeft, "LEFT")
        bindRepeatKey(binding.btnRight, "RIGHT")
        bindRepeatKey(binding.btnVolDown, "VOL_DOWN")
        bindRepeatKey(binding.btnVolUp, "VOL_UP")

        bindKey(binding.btnOk, "OK")
        bindKey(binding.btnBack, "BACK")
        bindKey(binding.btnHome, "HOME")
        bindKey(binding.btnRecents, "RECENTS")
        bindKey(binding.btnMenu, "MENU")
        bindKey(binding.btnPower, "POWER")
        bindKey(binding.btnMute, "MUTE")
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

        // WOW Tools Row
        binding.btnOpenGamepad.setOnClickListener {
            if (!ensureConnected()) return@setOnClickListener
            openGamepadDialog()
        }

        binding.btnOpenUrlOnTv.setOnClickListener {
            if (!ensureConnected()) return@setOnClickListener
            openUrlDialog()
        }

        binding.btnSendBanner.setOnClickListener {
            if (!TvClient.isConnected()) {
                Toast.makeText(requireContext(), "Откройте RemoteTV-TV на телевизоре для отправки баннеров", Toast.LENGTH_LONG).show()
                return@setOnClickListener
            }
            openBannerDialog()
        }

        binding.btnSleepTimer.setOnClickListener {
            openSleepTimerDialog()
        }

        // Observe Sleep / Power Off Timer countdown
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                SleepTimerManager.timerState.collect { st ->
                    binding.btnSleepTimer.text = if (st.remainingSeconds > 0) {
                        val icon = if (st.mode == TvTimerMode.POWER_OFF) "⏻" else "🌙"
                        "$icon ${SleepTimerManager.formatRemaining(st.remainingSeconds)}"
                    } else {
                        "🌙 Таймер"
                    }
                }
            }
        }

        refreshFavoriteAppsBar()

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

    @SuppressLint("ClickableViewAccessibility")
    private fun openGamepadDialog() {
        val gb = DialogGamepadBinding.inflate(layoutInflater)
        val dlg = AlertDialog.Builder(requireContext())
            .setView(gb.root)
            .create()

        fun bindHoldKey(btn: View, key: String) {
            btn.setOnTouchListener { v, event ->
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        v.isPressed = true
                        v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                        TvClient.sendKeyDirection(key, 1) // START_LONG
                        true
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        v.isPressed = false
                        TvClient.sendKeyDirection(key, 2) // END_LONG
                        true
                    }
                    else -> false
                }
            }
        }

        bindHoldKey(gb.btnGpUp, "UP")
        bindHoldKey(gb.btnGpDown, "DOWN")
        bindHoldKey(gb.btnGpLeft, "LEFT")
        bindHoldKey(gb.btnGpRight, "RIGHT")
        bindHoldKey(gb.btnGpA, "BTN_A")
        bindHoldKey(gb.btnGpB, "BTN_B")
        bindHoldKey(gb.btnGpX, "BTN_X")
        bindHoldKey(gb.btnGpY, "BTN_Y")
        bindHoldKey(gb.btnGpL1, "BTN_L1")
        bindHoldKey(gb.btnGpR1, "BTN_R1")
        bindHoldKey(gb.btnGpStart, "BTN_START")
        bindHoldKey(gb.btnGpSelect, "BTN_SELECT")

        gb.btnGpBack.setOnClickListener { TvClient.sendKey("BACK") }
        gb.btnCloseGamepad.setOnClickListener { dlg.dismiss() }

        dlg.show()
    }

    private fun openUrlDialog() {
        val input = EditText(requireContext()).apply {
            hint = "https://youtube.com/... или прямая ссылка .mp4 / .m3u8"
            setPadding(40, 28, 40, 28)
            setSingleLine(true)
            // Pre-fill if clipboard contains a URL
            val cm = requireContext().getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            val clip = cm.primaryClip?.takeIf { it.itemCount > 0 }
                ?.getItemAt(0)?.coerceToText(requireContext())?.toString().orEmpty().trim()
            if (clip.startsWith("http://", true) || clip.startsWith("https://", true)) {
                setText(clip)
                setSelection(clip.length)
            }
        }
        AlertDialog.Builder(requireContext())
            .setTitle("🌐 Открыть ссылку / видео на ТВ")
            .setMessage("Ссылки YouTube/сайты откроются на ТВ, а прямые потоки .mp4/.mkv/.m3u8 запустятся со звуком в ExoPlayer.")
            .setView(input)
            .setPositiveButton("Открыть на ТВ") { _, _ ->
                val url = input.text?.toString()?.trim().orEmpty()
                if (url.isNotBlank()) {
                    TvClient.openUrlOnTv(url)
                    PhonePrefs.addHistory(requireContext(), url)
                    Toast.makeText(requireContext(), "Ссылка отправлена на ТВ!", Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton("Отмена", null)
            .show()
    }

    private fun openBannerDialog() {
        val input = EditText(requireContext()).apply {
            hint = "Например: Ужин готов! 🍽"
            setPadding(40, 28, 40, 28)
            setSingleLine(true)
        }
        AlertDialog.Builder(requireContext())
            .setTitle("💬 Сообщение поверх экрана ТВ")
            .setMessage("Появится красивой плашкой на 8 секунд поверх любого фильма или игры на ТВ.")
            .setView(input)
            .setPositiveButton("Показать на ТВ") { _, _ ->
                val txt = input.text?.toString()?.trim().orEmpty()
                if (txt.isNotBlank()) {
                    TvClient.sendTvBanner(txt)
                    Toast.makeText(requireContext(), "Сообщение показано на экране ТВ", Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton("Отмена", null)
            .show()
    }

    private fun openSleepTimerDialog() {
        val current = SleepTimerManager.timerState.value
        val modeOptions = if (current.remainingSeconds > 0) {
            arrayOf(
                "🌙 Режим сна (усыпить ТВ)",
                "⏻ Выключение телевизора",
                "✕ Отменить текущий таймер (${SleepTimerManager.formatRemaining(current.remainingSeconds)})"
            )
        } else {
            arrayOf(
                "🌙 Режим сна (усыпить ТВ)",
                "⏻ Выключение телевизора"
            )
        }
        AlertDialog.Builder(requireContext())
            .setTitle("⏰ Таймер Android TV")
            .setItems(modeOptions) { _, which ->
                when (which) {
                    0 -> openTimerDurationDialog(TvTimerMode.SLEEP)
                    1 -> openTimerDurationDialog(TvTimerMode.POWER_OFF)
                    2 -> {
                        SleepTimerManager.cancel(notifyTv = true)
                        Toast.makeText(requireContext(), "Таймер отменён", Toast.LENGTH_SHORT).show()
                    }
                }
            }
            .show()
    }

    private fun openTimerDurationDialog(mode: TvTimerMode) {
        val title = if (mode == TvTimerMode.POWER_OFF) {
            "⏻ Выключить ТВ через:"
        } else {
            "🌙 Режим сна ТВ через:"
        }
        val options = arrayOf(
            "2 минуты (проверка)",
            "15 минут",
            "30 минут",
            "45 минут",
            "60 минут",
            "90 минут",
            "Отменить таймер"
        )
        val mins = intArrayOf(2, 15, 30, 45, 60, 90, 0)
        AlertDialog.Builder(requireContext())
            .setTitle(title)
            .setItems(options) { _, which ->
                val m = mins[which]
                if (m > 0) {
                    SleepTimerManager.start(m, mode)
                    val actionTxt = if (mode == TvTimerMode.POWER_OFF) "выключится" else "уснёт"
                    Toast.makeText(
                        requireContext(),
                        "ТВ $actionTxt через $m мин (за 1 мин появится уведомление)",
                        Toast.LENGTH_LONG
                    ).show()
                } else {
                    SleepTimerManager.cancel(notifyTv = true)
                    Toast.makeText(requireContext(), "Таймер отменён", Toast.LENGTH_SHORT).show()
                }
            }
            .show()
    }

    private fun stopRepeat() {
        activeRepeatRunnable?.let { repeatHandler.removeCallbacks(it) }
        activeRepeatRunnable = null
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

    override fun onResume() {
        super.onResume()
        if (_binding != null) refreshFavoriteAppsBar()
    }

    private fun refreshFavoriteAppsBar() {
        val ctx = context ?: return
        val favs = PhonePrefs.getFavoriteApps(ctx)
        binding.layoutFavApps.removeAllViews()
        if (favs.isEmpty()) {
            binding.scrollFavApps.visibility = View.GONE
            return
        }
        binding.scrollFavApps.visibility = View.VISIBLE
        val density = resources.displayMetrics.density
        val marginEndPx = (6 * density).toInt()
        val padHPx = (12 * density).toInt()
        for (app in favs) {
            val pill = AppCompatButton(ctx).apply {
                text = "★ ${app.name}"
                isAllCaps = false
                textSize = 12f
                setTextColor(0xFFFFFFFF.toInt())
                setBackgroundResource(R.drawable.bg_round_btn)
                setPadding(padHPx, 0, padHPx, 0)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    (36 * density).toInt()
                ).apply {
                    marginEnd = marginEndPx
                }
                setOnClickListener {
                    if (TvClient.isConnected()) {
                        TvClient.launchApp(app.pkg)
                        Toast.makeText(ctx, "Запуск: ${app.name}", Toast.LENGTH_SHORT).show()
                    } else {
                        Toast.makeText(ctx, "Подключитесь к RemoteTV-TV для запуска приложений", Toast.LENGTH_SHORT).show()
                    }
                }
                setOnLongClickListener {
                    PhonePrefs.toggleFavoriteApp(ctx, app)
                    refreshFavoriteAppsBar()
                    Toast.makeText(ctx, "Убрано из избранного: ${app.name}", Toast.LENGTH_SHORT).show()
                    true
                }
            }
            binding.layoutFavApps.addView(pill)
        }
    }

    override fun onDestroyView() {
        stopRepeat()
        VoiceSearchManager.stop()
        super.onDestroyView()
        _binding = null
    }
}
