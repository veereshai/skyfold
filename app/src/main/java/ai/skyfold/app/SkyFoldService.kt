package ai.skyfold.app

import android.accessibilityservice.AccessibilityService
import android.content.Intent
import android.view.accessibility.AccessibilityEvent

/** The accessibility service: owns the agent and everything it draws. */
class SkyFoldService : AccessibilityService() {
    lateinit var agent: Agent
        private set
    private lateinit var phone: PhoneControl
    private lateinit var speaker: Speaker
    private var overlay: MicOverlay? = null
    private var pill: Pill? = null
    private var hud: Hud? = null

    override fun onServiceConnected() {
        val settings = Settings(this)
        phone = PhoneControl(this)
        speaker = Speaker(this)
        val hud = Hud(this).also { it.show(); this.hud = it }
        agent = Agent(phone, LlamaClient { settings.serverUrl }, AndroidSpeechInput(this), speaker, settings, hud, DeviceFacts(this))
        val pill = Pill(this, agent).also { this.pill = it }
        showMicButton(settings.micButton)
        hud.onCircle = { overlay?.avoid(it); pill.avoid(it) }
        hud.alsoHide = { listOfNotNull(overlay?.view, pill.view) }
        phone.letThrough = { x, y, touch ->
            pill.letThrough(x, y) { overlay?.letThrough(x, y, touch) ?: touch() }
        }
        instance = this
    }

    fun showMicButton(on: Boolean) {
        overlay?.hide()
        overlay = if (on) MicOverlay(this, agent).also { it.show() } else null
    }

    fun closePanel() = phone.closePanel()

    override fun onAccessibilityEvent(event: AccessibilityEvent) {
        if (::phone.isInitialized) {
            // Our own bubble changes its text while we work. That isn't the phone reacting.
            if (event.packageName?.toString() != packageName) {
                phone.onScreenEvent(event.eventTime, event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED)
            }
            if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED &&
                event.packageName == "com.android.vending"
            ) phone.invalidateAppCache()
        }
    }

    override fun onInterrupt() {
        if (::agent.isInitialized) agent.stop()
    }

    override fun onUnbind(intent: Intent?): Boolean {
        teardown()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        teardown()
        super.onDestroy()
    }

    private fun teardown() {
        if (instance === this) instance = null
        overlay?.hide()
        overlay = null
        pill?.close()
        pill = null
        hud?.close()
        hud = null
        if (::agent.isInitialized) agent.close()
        if (::speaker.isInitialized) speaker.shutdown()
    }

    companion object {
        @Volatile var instance: SkyFoldService? = null
            private set
    }
}
