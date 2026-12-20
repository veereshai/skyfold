package ai.skyfold.app

import android.content.Context

/** Small preferences store shared by the activity and the service. */
class Settings(context: Context) {
    private val prefs = context.getSharedPreferences("skyfold", Context.MODE_PRIVATE)

    var serverUrl: String
        get() = prefs.getString("server_url", "http://127.0.0.1:8080")!!
        set(v) = prefs.edit().putString("server_url", v).apply()

    /** Sico-GUI is trained with thinking on. Turning it off is faster but less reliable. */
    var thinking: Boolean
        get() = prefs.getBoolean("thinking", true)
        set(v) = prefs.edit().putBoolean("thinking", v).apply()

    var maxSteps: Int
        get() = prefs.getInt("max_steps", 15)
        set(v) = prefs.edit().putInt("max_steps", v).apply()
}
