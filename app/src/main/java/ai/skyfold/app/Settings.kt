package ai.skyfold.app

import android.content.Context

/** Small preferences store shared by the activity and the service. */
class Settings(context: Context) {
    private val prefs = context.getSharedPreferences("skyfold", Context.MODE_PRIVATE)

    var serverUrl: String
        get() = prefs.getString("server_url", "http://127.0.0.1:8080")!!
        set(v) = prefs.edit().putString("server_url", v).apply()

    /**
     * Sico-GUI is trained with thinking on, but on the phone a thinking step can produce
     * 1,000+ tokens and take a minute. Off by default for speed.
     */
    var thinking: Boolean
        get() = prefs.getBoolean("thinking_v2", false)
        set(v) = prefs.edit().putBoolean("thinking_v2", v).apply()

    /** Long edge of the screenshot sent to the model, in pixels. Smaller = fewer image tokens. */
    var screenshotSize: Int
        get() = prefs.getInt("screenshot_size", 768)
        set(v) = prefs.edit().putInt("screenshot_size", v).apply()

    var maxSteps: Int
        get() = prefs.getInt("max_steps", 15)
        set(v) = prefs.edit().putInt("max_steps", v).apply()
}
