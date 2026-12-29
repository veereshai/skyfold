package ai.skyfold.app

import android.Manifest
import android.app.Activity
import android.app.StatusBarManager
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.drawable.Icon
import android.os.Build
import android.os.Bundle
import android.provider.Settings as AndroidSettings
import android.text.InputType
import android.view.ViewGroup
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/** Setup screen: turn on the service, grant the mic, point at the model server, test commands. */
class SetupActivity : Activity() {
    private val scope: CoroutineScope = MainScope()
    private lateinit var settings: Settings
    private lateinit var state: TextView
    private lateinit var activity: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        settings = Settings(this)
        val pad = (16 * resources.displayMetrics.density).toInt()
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(pad, pad, pad, pad) }

        col.addView(TextView(this).apply { text = "SkyFold"; textSize = 26f })
        col.addView(TextView(this).apply {
            text = "A voice agent that runs entirely on this phone. Turn on the service, grant the microphone, " +
                "then open SkyFold from the app icon, the quick panel or the side button and speak."
        })
        state = TextView(this).apply { setPadding(0, pad, 0, pad) }
        col.addView(state)

        col.addView(button("1. Turn on SkyFold in Accessibility settings") {
            startActivity(Intent(AndroidSettings.ACTION_ACCESSIBILITY_SETTINGS))
        })
        col.addView(button("2. Allow the microphone") {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 1)
        })

        if (Build.VERSION.SDK_INT >= 33) col.addView(button("Add SkyFold to the quick panel") {
            getSystemService(StatusBarManager::class.java).requestAddTileService(
                ComponentName(this, TalkTile::class.java), getString(R.string.app_name), Icon.createWithResource(this, R.drawable.ic_mic), mainExecutor,
            ) {}
        })
        col.addView(TextView(this).apply {
            text = "To use the side button: Settings > Advanced features > Side button > Double press, and choose SkyFold."
        })
        col.addView(CheckBox(this).apply {
            text = "Keep a mic button on the screen all the time"
            isChecked = settings.micButton
            setOnCheckedChangeListener { _, on ->
                settings.micButton = on
                SkyFoldService.instance?.showMicButton(on)
            }
        })

        val url = EditText(this).apply {
            setText(settings.serverUrl)
            hint = "Model server URL"
            inputType = InputType.TYPE_TEXT_VARIATION_URI
        }
        col.addView(url)
        val thinking = CheckBox(this).apply {
            text = "Let the model think before acting (much slower on the phone, sometimes more accurate)"
            isChecked = settings.thinking
            setOnCheckedChangeListener { _, on -> settings.thinking = on }
        }
        col.addView(thinking)
        col.addView(button("3. Check model server") {
            settings.serverUrl = url.text.toString().trim()
            scope.launch {
                val ok = LlamaClient { settings.serverUrl }.health()
                state.text = if (ok) "Model server is up." else "Can't reach the model server at ${settings.serverUrl}. See docs/SETUP.md, step 5."
            }
        })

        val cmd = EditText(this).apply { hint = "Type a command to test, e.g. open camera" }
        col.addView(cmd)
        col.addView(button("Run command") {
            val svc = SkyFoldService.instance
            if (svc == null) state.text = "Turn on the accessibility service first." else {
                moveTaskToBack(true)
                svc.agent.run(cmd.text.toString())
            }
        })
        col.addView(button("Stop") { SkyFoldService.instance?.agent?.stop() })

        col.addView(TextView(this).apply { text = "Recent activity"; textSize = 18f; setPadding(0, pad, 0, 0) })
        col.addView(button("Refresh") { showActivity() })
        activity = TextView(this).apply {
            typeface = android.graphics.Typeface.MONOSPACE
            textSize = 11f
            setTextIsSelectable(true)
        }
        col.addView(activity)

        setContentView(ScrollView(this).apply { addView(col) })
    }

    override fun onResume() {
        super.onResume()
        val svc = SkyFoldService.instance != null
        val mic = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        state.text = "Accessibility service: ${if (svc) "on" else "off"}\nMicrophone: ${if (mic) "allowed" else "not allowed"}"
        showActivity()
    }

    private fun showActivity() {
        val lines = SkyFoldService.instance?.agent?.recentLog().orEmpty()
        activity.text = if (lines.isEmpty()) "Nothing yet." else lines.asReversed().joinToString("\n")
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private fun button(label: String, onClick: () -> Unit) = Button(this).apply {
        text = label
        isAllCaps = false
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        setOnClickListener { onClick() }
    }
}
