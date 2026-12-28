package ai.skyfold.app

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle

/**
 * What the app icon, the side button and the "digital assistant" gesture open. It has no screen of its own: it starts
 * listening on top of whatever is open, or stops if SkyFold is already in use. Until setup is done, it opens that.
 */
class MainActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val agent = SkyFoldService.instance?.agent
        val mic = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        if (agent != null && mic) agent.toggle() else startActivity(Intent(this, SetupActivity::class.java))
        finish()
    }
}
