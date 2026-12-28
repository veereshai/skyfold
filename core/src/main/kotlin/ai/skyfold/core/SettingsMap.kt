package ai.skyfold.core

/**
 * Where common settings live on Samsung phones, so "where is NFC?" can go straight there. [action] opens the page and
 * [labels] are the row's possible names on it (they vary by language region and One UI version). [page] marks rows
 * that lead to another page; the others are switches, which are only ever pointed at and never tapped. [unreadable] marks
 * rows that Samsung leaves out of what it tells accessibility services, so only the model can see them.
 */
class SettingPlace(val section: String, val action: String, val labels: List<String>, val page: Boolean, val unreadable: Boolean = false)

object SettingsMap {
    private const val A = "android.settings."
    private class Section(val name: String, val action: String)

    private val connections = Section("Connections", A + "WIRELESS_SETTINGS")
    private val display = Section("Display", A + "DISPLAY_SETTINGS")
    private val sounds = Section("Sounds and vibration", A + "SOUND_SETTINGS")
    private val main = Section("Settings", A + "SETTINGS")

    private fun row(said: String, s: Section, vararg labels: String, page: Boolean = true, unreadable: Boolean = false) =
        Regex("^(?:$said)$") to SettingPlace(s.name, s.action, labels.toList(), page, unreadable)

    private val places = listOf(
        row("nfc|contactless(?: payments?)?|nfc and contactless payments", connections, "NFC and contactless payments", "NFC"),
        row("wi ?fi|wireless", connections, "Wi-Fi"),
        row("bluetooth", connections, "Bluetooth"),
        row("(?:airplane|aeroplane|flight)(?: mode)?", connections, "Airplane mode", "Flight mode", page = false, unreadable = true),
        row("(?:mobile )?hot ?spot|tethering|mobile hotspot and tethering", connections, "Mobile Hotspot and Tethering", "Mobile Hotspot"),
        row("(?:mobile )?data usage", connections, "Data usage"),
        row("sims?(?: card)?(?: manager)?|e ?sim", connections, "SIM manager"),
        row("ultra ?wideband|uwb", connections, "Ultra-wideband (UWB)", page = false, unreadable = true),
        row("screen time ?out|auto lock|screen lock time", display, "Screen timeout"),
        row("(?:font|text) size|font(?: size and style)?", display, "Font size and style"),
        row("screen (?:layout and )?zoom", display, "Screen layout and zoom", "Screen zoom"),
        row("screen mode", display, "Screen mode"),
        row("(?:screen )?brightness", display, "Brightness", page = false),
        row("dark(?: mode| theme)?", display, "Dark mode settings", "Dark"),
        row("navigation (?:bar|buttons|gestures)", display, "Navigation bar"),
        row("eye comfort(?: shield)?|blue light(?: filter)?|night light", display, "Eye comfort shield"),
        row("edge panels?", display, "Edge panels"),
        row("ring ?tone", sounds, "Ringtone"),
        row("volume", sounds, "Volume"),
        row("vibration(?: intensity)?", sounds, "Vibration intensity"),
        row("(?:notifications?)", main, "Notifications"),
        row("(?:accessibility)", main, "Accessibility"),
        row("(?:storage|device care|memory)", main, "Device care"),
        row("(?:battery)", main, "Battery"),
        row("(?:display|screen)", main, "Display"),
        row("(?:sounds?(?: and vibration)?)", main, "Sounds and vibration"),
        row("(?:connections|network)", main, "Connections"),
        row("(?:apps|app permissions)", main, "Apps"),
        row("(?:language|keyboard|date|time|date and time|reset|general management)", main, "General management"),
        row("(?:software update|system update)", main, "Software update"),
        row("(?:about phone|phone number|model number|serial number|imei)", main, "About phone"),
        row("(?:developer options|usb debugging|stay awake)", main, "Developer options"),
        row("(?:modes(?: and routines)?|routines|do not disturb)", main, "Modes and Routines"),
        row("(?:galaxy ai)", main, "Galaxy AI"),
        row("(?:digital wellbeing|screen time)", main, "Digital Wellbeing"),
        row("(?:fingerprints?|face recognition|screen lock|lock screen)", main, "Security and privacy", "Lock screen and AOD"),
    )

    fun find(said: String): SettingPlace? {
        val s = Text.normalize(said).removeSuffix(" settings").removeSuffix(" setting").removeSuffix(" option")
        return places.firstOrNull { it.first.matches(s) }?.second
    }
}
