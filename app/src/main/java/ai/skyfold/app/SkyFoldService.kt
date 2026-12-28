package ai.skyfold.app

import android.accessibilityservice.AccessibilityService
import android.content.Intent
import android.view.accessibility.AccessibilityEvent

/** The accessibility service: owns the agent and the floating mic button. */
class SkyFoldService : AccessibilityService() {
    lateinit var agent: Agent
        private set
    private lateinit var phone: PhoneControl
    private lateinit var speaker: Speaker
    private var overlay: MicOverlay? = null
    private var hud: Hud? = null

    override fun onServiceConnected() {
        val settings = Settings(this)
        phone = PhoneControl(this)
        speaker = Speaker(this)
        val hud = Hud(this).also { it.show(); this.hud = it }
        agent = Agent(phone, LlamaClient { settings.serverUrl }, AndroidSpeechInput(this), speaker, settings, hud, DeviceFacts(this))
        overlay = MicOverlay(this, agent).also {
            it.show()
            hud.onCircle = it::avoid
            hud.alsoHide = { it.view }
            phone.letThrough = it::letThrough
        }
        instance = this
        agent.warmUp()
    }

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
