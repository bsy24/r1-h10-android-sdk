package com.ringfitness.capture.demo

/** Monotonic times are recorded on the phone. Prompts bound the search for the motion,
 * while the sensor waveforms provide the actual clock anchors. */
internal class JointShakeGuide {
    var stage = "waiting"
        private set
    var attempt = 0
        private set
    var openPrompt = 0L
        private set
    var openDone = 0L
        private set
    var reconnectPrompt = 0L
        private set
    private var reconnectPending = false
    var closeRequested = 0L
        private set
    var closePrompt = 0L
        private set
    var closeDone = 0L
        private set

    val prompting get() = stage == "opening" || stage == "reconnect" || stage == "closing"
    val exercising get() = stage == "active" || stage == "reconnect"
    val prompt get() = when (stage) {
        "opening" -> openPrompt
        "reconnect" -> reconnectPrompt
        "closing" -> closePrompt
        else -> 0L
    }
    fun readyForOpening(): Boolean {
        if (stage != "waiting") return false
        stage = "opening"
        attempt++
        return true
    }
    // Coalesce overlapping outages. A second drop invalidates any in-flight confirmation.
    fun linkLost() {
        if (exercising) {
            reconnectPending = true
            reconnectPrompt = 0L
            stage = "active"
        } else if (prompting) {
            retry()
        }
    }
    fun readyForReconnect(): Boolean {
        if (!reconnectPending || stage != "active") return false
        reconnectPending = false
        stage = "reconnect"
        attempt++
        return true
    }
    fun skipReconnect(): Boolean {
        if (stage != "reconnect") return false
        reconnectPrompt = 0L
        stage = "active"
        return true
    }
    fun requestClose(now: Long): Boolean {
        if (!exercising || now <= openDone) return false
        reconnectPending = false
        reconnectPrompt = 0L
        closeRequested = now
        stage = "closing"
        attempt++
        return true
    }
    fun current(step: String, number: Int) = prompting && stage == step && attempt == number

    fun shown(now: Long): Boolean {
        if (!prompting || prompt != 0L || now <= 0L || (stage == "closing" && now < closeRequested)) return false
        if (stage == "reconnect" && now <= openDone) return false
        setPrompt(now)
        return true
    }
    private fun setPrompt(time: Long) {
        when (stage) {
            "opening" -> openPrompt = time
            "reconnect" -> reconnectPrompt = time
            "closing" -> closePrompt = time
        }
    }
    fun expired(now: Long) = prompt != 0L && now - prompt > MAX_WINDOW_NS
    fun canConfirm(now: Long) = prompting && prompt > 0L && now - prompt in MIN_ACTION_NS..MAX_WINDOW_NS
    fun retry(): Boolean {
        if (!prompting || prompt == 0L) return false
        setPrompt(0L)
        attempt++
        return true
    }
    fun confirm(now: Long): Boolean {
        if (!canConfirm(now)) return false
        when (stage) {
            "opening" -> { openDone = now; stage = "active" }
            "reconnect" -> { reconnectPrompt = 0L; stage = "active" }
            "closing" -> { closeDone = now; stage = "finishing" }
        }
        return true
    }
    fun exerciseElapsedMs(now: Long): Long =
        if (openDone == 0L) 0L else ((closeRequested.takeIf { it > 0L } ?: now) - openDone).coerceAtLeast(0L) / 1_000_000L

    companion object {
        const val MIN_ACTION_NS = 3_000_000_000L
        const val MAX_WINDOW_NS = 30_000_000_000L
        const val STOP_TAIL_NS = 1_200_000_000L
        const val CLOSING_WARNING_MS = 40_000L
    }
}
