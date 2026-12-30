package cc.catsco.core

/** Keep the original mode values. Weather is a preference within the Qingjian theme. */
object MobileAppearance {
    const val SUNNY = "qingjian"
    val weather = setOf(SUNNY, "rain", "dusk", "night")
    val supported = weather + setOf("light", "dark", "system")

    fun restore(stored: String?, existingAccount: Boolean): String =
        stored?.takeIf { it in supported } ?: if (existingAccount) "system" else SUNNY

    fun lastWeather(stored: String?): String = stored?.takeIf { it in weather } ?: SUNNY
}
