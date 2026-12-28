package com.urduvoice.keyboard

import android.Manifest
import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.inputmethodservice.InputMethodService
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.ImageButton
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

class UrduVoiceImeService : InputMethodService() {
    companion object {
        private const val LANGUAGE_URDU = "ur"
        private const val SPEECH_RMS_THRESHOLD = 0.03f
        private const val AUTO_STOP_AFTER_EOU_MS = 1_300L
        private const val AUTO_STOP_SILENCE_MS = 2_600L
        private const val AUTO_STOP_NO_SPEECH_MS = 6_000L
    }

    private enum class VoiceState {
        IDLE,
        LISTENING,
        FINISHING,
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val recorder = VoiceRecorder()

    private var rootView: View? = null
    private var viewStatusDot: View? = null
    private var tvStatus: TextView? = null
    private var tvPreview: TextView? = null
    private var tvHint: TextView? = null
    private var btnMic: ImageButton? = null
    private var viewMicHalo: View? = null
    private var viewMicPulse: View? = null
    private var btnUndo: ImageButton? = null

    @Volatile
    private var voiceState: VoiceState = VoiceState.IDLE

    @Volatile
    private var sessionStartMs: Long = 0L

    @Volatile
    private var lastVoiceMs: Long = 0L

    @Volatile
    private var lastEouHighMs: Long = 0L

    @Volatile
    private var hasHeardSpeech: Boolean = false

    private var lastDictationCommittedChars: Int = 0
    private var currentTurnCommittedChars: Int = 0

    private val repeatDeleteRunnable = object : Runnable {
        override fun run() {
            performBackspace()
            mainHandler.postDelayed(this, 65L)
        }
    }

    override fun onCreate() {
        super.onCreate()
        TinyAsrEngine.ensureLoaded(applicationContext)
        serviceScope.launch {
            TinyAsrEngine.state.collect { modelState ->
                updateModelUi(modelState)
            }
        }
    }

    override fun onCreateInputView(): View {
        val view = layoutInflater.inflate(R.layout.keyboard_view, null)
        rootView = view

        val baseBottomPad = view.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(view) { v, insets ->
            val navBottom = insets.getInsets(WindowInsetsCompat.Type.navigationBars()).bottom
            v.setPadding(v.paddingLeft, v.paddingTop, v.paddingRight, baseBottomPad + navBottom)
            insets
        }
        viewStatusDot = view.findViewById(R.id.view_status_dot)
        tvStatus = view.findViewById(R.id.tv_status)
        tvPreview = view.findViewById(R.id.tv_preview)
        tvHint = view.findViewById(R.id.tv_hint)
        btnMic = view.findViewById(R.id.btn_mic)
        viewMicHalo = view.findViewById(R.id.view_mic_halo)
        viewMicPulse = view.findViewById(R.id.view_mic_pulse)
        btnUndo = view.findViewById(R.id.btn_undo)

        btnMic?.setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
            toggleVoiceCapture()
        }

        btnUndo?.setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
            undoLastDictation()
        }

        view.findViewById<ImageButton>(R.id.btn_hide_kb).setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
            stopListeningIfNeeded(commitPending = true)
            requestHideSelf(0)
        }

        // Essential Urdu punctuation chips
        wirePunctuationKey(view.findViewById(R.id.key_urdu_comma), "، ")
        wirePunctuationKey(view.findViewById(R.id.key_urdu_question), "؟ ")
        wirePunctuationKey(view.findViewById(R.id.key_urdu_fullstop), "۔ ")

        // Switch keyboard
        view.findViewById<ImageButton>(R.id.btn_switch_kb).apply {
            setOnClickListener {
                it.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                stopListeningIfNeeded(commitPending = true)
                val switched = switchToNextInputMethod(false)
                if (!switched) {
                    showKeyboardPicker()
                }
            }
            setOnLongClickListener {
                it.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                showKeyboardPicker()
                true
            }
        }

        // Space pill
        view.findViewById<TextView>(R.id.btn_space).setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
            currentInputConnection?.commitText(" ", 1)
        }

        // Backspace with hold-to-repeat
        view.findViewById<ImageButton>(R.id.btn_backspace).setOnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    v.isPressed = true
                    v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                    performBackspace()
                    mainHandler.removeCallbacks(repeatDeleteRunnable)
                    mainHandler.postDelayed(repeatDeleteRunnable, 380L)
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    v.isPressed = false
                    mainHandler.removeCallbacks(repeatDeleteRunnable)
                    true
                }
                else -> false
            }
        }

        // Enter / Send
        view.findViewById<ImageButton>(R.id.btn_enter).setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
            stopListeningIfNeeded(commitPending = true)
            performEnterAction()
        }

        updateModelUi(TinyAsrEngine.state.value)
        updateUndoUi()
        return view
    }

    override fun onStartInputView(info: EditorInfo?, restarting: Boolean) {
        super.onStartInputView(info, restarting)
        TinyAsrEngine.ensureLoaded(applicationContext)
        updateModelUi(TinyAsrEngine.state.value)
        updateUndoUi()
    }

    override fun onFinishInputView(finishingInput: Boolean) {
        super.onFinishInputView(finishingInput)
        mainHandler.removeCallbacks(repeatDeleteRunnable)
        stopListeningIfNeeded(commitPending = true)
    }

    override fun onDestroy() {
        mainHandler.removeCallbacks(repeatDeleteRunnable)
        recorder.stop()
        TinyAsrEngine.cancelSession()
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun wirePunctuationKey(view: TextView, text: String) {
        view.setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
            currentInputConnection?.commitText(text, 1)
        }
    }

    private fun toggleVoiceCapture() {
        when (voiceState) {
            VoiceState.IDLE -> startListening()
            VoiceState.LISTENING -> stopListeningAndFinish()
            VoiceState.FINISHING -> Unit
        }
    }

    private fun startListening() {
        if (!hasMicPermission()) {
            setStatus(getString(R.string.status_no_permission), R.color.kb_loading)
            val intent = Intent(this, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            startActivity(intent)
            return
        }

        val modelState = TinyAsrEngine.state.value
        if (modelState !is ModelState.Ready) {
            TinyAsrEngine.ensureLoaded(applicationContext)
            updateModelUi(TinyAsrEngine.state.value)
            return
        }

        voiceState = VoiceState.LISTENING
        sessionStartMs = SystemClock.uptimeMillis()
        lastVoiceMs = sessionStartMs
        lastEouHighMs = 0L
        hasHeardSpeech = false
        currentTurnCommittedChars = 0

        tvPreview?.text = ""
        updateVoiceUi()

        val am = getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        val isLowEndDevice = (am?.isLowRamDevice == true) ||
            (Runtime.getRuntime().availableProcessors() <= 4)

        TinyAsrEngine.startSession(lang = LANGUAGE_URDU, beam = 4, lowCpu = isLowEndDevice) { started, err ->
            if (!started) {
                mainHandler.post {
                    voiceState = VoiceState.IDLE
                    setStatus(err ?: "Session error", R.color.kb_listening)
                    updateVoiceUi()
                }
                return@startSession
            }

            val recOk = recorder.start(
                onChunk = { pcm, len, rms ->
                    handleAudioChunk(pcm, len, rms)
                },
                onError = { recErr ->
                    mainHandler.post {
                        voiceState = VoiceState.IDLE
                        TinyAsrEngine.cancelSession()
                        setStatus(recErr, R.color.kb_listening)
                        updateVoiceUi()
                    }
                },
            )

            if (!recOk) {
                TinyAsrEngine.cancelSession()
                mainHandler.post {
                    voiceState = VoiceState.IDLE
                    updateVoiceUi()
                }
            }
        }
    }

    private fun handleAudioChunk(pcm: FloatArray, len: Int, rms: Float) {
        if (voiceState != VoiceState.LISTENING) return
        val now = SystemClock.uptimeMillis()

        if (rms >= SPEECH_RMS_THRESHOLD) {
            lastVoiceMs = now
            lastEouHighMs = 0L
        }

        // Smooth voice-reactive pulse animation
        val scale = 1.0f + (rms * 3.4f).coerceIn(0f, 0.48f)
        mainHandler.post {
            if (voiceState == VoiceState.LISTENING) {
                viewMicPulse?.animate()
                    ?.scaleX(scale)
                    ?.scaleY(scale)
                    ?.setDuration(75L)
                    ?.start()
            }
        }

        TinyAsrEngine.pushAudio(pcm, len) { events ->
            handleAsrEvents(events)
        }

        val shouldAutoStop = when {
            hasHeardSpeech && lastEouHighMs > 0L &&
                (now - lastEouHighMs) >= AUTO_STOP_AFTER_EOU_MS &&
                (now - lastVoiceMs) >= 1_000L -> true

            hasHeardSpeech && (now - lastVoiceMs) >= AUTO_STOP_SILENCE_MS -> true

            !hasHeardSpeech && (now - sessionStartMs) >= AUTO_STOP_NO_SPEECH_MS -> true

            else -> false
        }

        if (shouldAutoStop) {
            mainHandler.post {
                if (voiceState == VoiceState.LISTENING) {
                    stopListeningAndFinish()
                }
            }
        }
    }

    private fun handleAsrEvents(events: List<AsrEvent>) {
        val now = SystemClock.uptimeMillis()
        mainHandler.post {
            for (event in events) {
                when (event) {
                    is AsrEvent.Partial -> {
                        if (event.text.isNotBlank()) {
                            hasHeardSpeech = true
                            lastVoiceMs = now
                            lastEouHighMs = 0L
                        }
                        tvPreview?.text = event.text
                    }
                    is AsrEvent.Commit -> {
                        if (event.text.isNotBlank()) {
                            hasHeardSpeech = true
                            lastVoiceMs = now
                            commitDictatedText(event.text)
                            tvPreview?.text = ""
                        }
                    }
                    is AsrEvent.Replace -> {
                        if (event.text.isNotBlank()) {
                            commitDictatedText(event.text)
                            tvPreview?.text = ""
                        }
                    }
                    is AsrEvent.Eou -> {
                        if (hasHeardSpeech && event.probability >= 0.55f) {
                            lastEouHighMs = now
                        }
                    }
                }
            }
        }
    }

    private fun stopListeningAndFinish() {
        if (voiceState != VoiceState.LISTENING) return
        voiceState = VoiceState.FINISHING
        updateVoiceUi()

        Thread {
            recorder.stop()
            TinyAsrEngine.finishSession { finalEvents ->
                mainHandler.post {
                    for (event in finalEvents) {
                        when (event) {
                            is AsrEvent.Commit -> if (event.text.isNotBlank()) commitDictatedText(event.text)
                            is AsrEvent.Replace -> if (event.text.isNotBlank()) commitDictatedText(event.text)
                            is AsrEvent.Partial, is AsrEvent.Eou -> Unit
                        }
                    }
                    if (currentTurnCommittedChars > 0) {
                        lastDictationCommittedChars = currentTurnCommittedChars
                        updateUndoUi()
                    }
                    tvPreview?.text = ""
                    voiceState = VoiceState.IDLE
                    updateVoiceUi()
                    updateModelUi(TinyAsrEngine.state.value)
                }
            }
        }.start()
    }

    private fun stopListeningIfNeeded(commitPending: Boolean) {
        if (voiceState == VoiceState.LISTENING) {
            if (commitPending) {
                stopListeningAndFinish()
            } else {
                voiceState = VoiceState.IDLE
                recorder.stop()
                TinyAsrEngine.cancelSession()
                tvPreview?.text = ""
                updateVoiceUi()
            }
        }
    }

    private fun commitDictatedText(rawText: String) {
        val text = rawText.trim()
        if (text.isEmpty()) return
        val ic = currentInputConnection ?: return

        val before = ic.getTextBeforeCursor(1, 0)
        val startsWithPunctuation = text[0] in charArrayOf('۔', '،', '؟', '!', '.', ',', '?')
        val needsSpace = !before.isNullOrEmpty() && !before[0].isWhitespace() && !startsWithPunctuation
        val toCommit = if (needsSpace) " $text" else text

        ic.commitText(toCommit, 1)
        currentTurnCommittedChars += toCommit.length
        lastDictationCommittedChars = currentTurnCommittedChars
        updateUndoUi()
    }

    private fun undoLastDictation() {
        val count = lastDictationCommittedChars
        if (count <= 0) return
        currentInputConnection?.deleteSurroundingText(count, 0)
        lastDictationCommittedChars = 0
        currentTurnCommittedChars = 0
        updateUndoUi()
    }

    private fun performBackspace() {
        val ic = currentInputConnection ?: return
        val selected = ic.getSelectedText(0)
        if (!selected.isNullOrEmpty()) {
            ic.commitText("", 1)
        } else {
            ic.deleteSurroundingText(1, 0)
        }
        if (lastDictationCommittedChars > 0) {
            lastDictationCommittedChars = (lastDictationCommittedChars - 1).coerceAtLeast(0)
            updateUndoUi()
        }
    }

    private fun performEnterAction() {
        val ic = currentInputConnection ?: return
        val info = currentInputEditorInfo
        val action = info?.imeOptions?.and(EditorInfo.IME_MASK_ACTION) ?: EditorInfo.IME_ACTION_NONE
        val noEnterAction = (info?.imeOptions ?: 0) and EditorInfo.IME_FLAG_NO_ENTER_ACTION != 0

        if (!noEnterAction && action in setOf(
                EditorInfo.IME_ACTION_SEND,
                EditorInfo.IME_ACTION_SEARCH,
                EditorInfo.IME_ACTION_GO,
                EditorInfo.IME_ACTION_DONE,
                EditorInfo.IME_ACTION_NEXT,
            )
        ) {
            ic.performEditorAction(action)
        } else {
            ic.sendKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER))
            ic.sendKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ENTER))
        }
    }

    private fun showKeyboardPicker() {
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.showInputMethodPicker()
    }

    private fun hasMicPermission(): Boolean {
        return ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.RECORD_AUDIO,
        ) == PackageManager.PERMISSION_GRANTED
    }

    private fun setStatus(text: String, dotColorRes: Int) {
        tvStatus?.text = text
        val color = ContextCompat.getColor(this, dotColorRes)
        viewStatusDot?.backgroundTintList = ColorStateList.valueOf(color)
    }

    private fun updateModelUi(state: ModelState) {
        if (voiceState != VoiceState.IDLE) return
        when (state) {
            is ModelState.Idle, is ModelState.Loading -> {
                setStatus(getString(R.string.status_loading), R.color.kb_loading)
                btnMic?.alpha = 0.6f
            }
            is ModelState.Ready -> {
                if (hasMicPermission()) {
                    setStatus(getString(R.string.status_ready), R.color.kb_accent)
                } else {
                    setStatus(getString(R.string.status_no_permission), R.color.kb_loading)
                }
                btnMic?.alpha = 1.0f
            }
            is ModelState.Error -> {
                setStatus(state.message, R.color.kb_listening)
                btnMic?.alpha = 0.6f
            }
        }
    }

    private fun updateVoiceUi() {
        when (voiceState) {
            VoiceState.IDLE -> {
                btnMic?.setBackgroundResource(R.drawable.bg_mic_idle)
                btnMic?.setImageResource(R.drawable.ic_mic)
                viewMicHalo?.visibility = View.VISIBLE
                viewMicPulse?.animate()?.cancel()
                viewMicPulse?.visibility = View.INVISIBLE
                viewMicPulse?.scaleX = 1.0f
                viewMicPulse?.scaleY = 1.0f
                tvHint?.text = getString(R.string.hint_tap_to_speak)
            }
            VoiceState.LISTENING -> {
                btnMic?.setBackgroundResource(R.drawable.bg_mic_listening)
                btnMic?.setImageResource(R.drawable.ic_stop)
                viewMicHalo?.visibility = View.INVISIBLE
                viewMicPulse?.visibility = View.VISIBLE
                setStatus(getString(R.string.status_listening), R.color.kb_listening)
                tvHint?.text = getString(R.string.hint_listening)
            }
            VoiceState.FINISHING -> {
                btnMic?.setBackgroundResource(R.drawable.bg_mic_idle)
                btnMic?.setImageResource(R.drawable.ic_mic)
                viewMicHalo?.visibility = View.VISIBLE
                viewMicPulse?.animate()?.cancel()
                viewMicPulse?.visibility = View.INVISIBLE
                setStatus(getString(R.string.status_processing), R.color.kb_processing)
                tvHint?.text = getString(R.string.status_processing)
            }
        }
    }

    private fun updateUndoUi() {
        val enabled = lastDictationCommittedChars > 0
        btnUndo?.isEnabled = enabled
        btnUndo?.visibility = if (enabled) View.VISIBLE else View.GONE
    }
}
