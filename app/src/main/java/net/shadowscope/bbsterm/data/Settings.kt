package net.shadowscope.bbsterm.data

import android.content.Context

/** App-wide display and keyboard settings. */
data class Settings(
    /** How many columns of the 80-column screen fit across the phone. */
    val viewColumns: Int = 40,
    /** Screens wider than [viewColumns] (an 80-column session, or a door the BBS
     *  switched to 80 columns): true = shrink to show the whole width,
     *  false = keep the text size and pan with a finger. */
    val fitWideScreens: Boolean = false,
    /** Follow the BBS when it switches the screen size (ESC[=1h / ESC[=3h). */
    val followModeSwitches: Boolean = true,
    /** Pan sideways automatically to keep the cursor in view. */
    val followCursor: Boolean = true,
    /** Font used for 25-row screens; 50-row screens always use the 8x8 font. */
    val font: String = "IBM VGA 8x16",
    /** Smooth (filtered) scaling instead of sharp pixels. */
    val smoothScaling: Boolean = false,
    val showKeyBar: Boolean = true,
    val showFunctionKeys: Boolean = false,
    val vibrateOnBell: Boolean = true,
    val keepScreenOn: Boolean = true,
    /** Start every session with iCE colours on (blink shown as bright background). */
    val iceColors: Boolean = false,
    /** Treat ESC[M / ESC[N as ANSI music instead of "delete line". */
    val musicOnCsiM: Boolean = false,
    /** Play sounds and ANSI music the BBS sends (SyncTERM sound commands). */
    val playSounds: Boolean = true,
    /** Start a Zmodem download as soon as the BBS starts sending. */
    val zmodemAutoStart: Boolean = true,
    /** When the BBS hangs up (you logged off), go back to the phone book by itself. */
    val closeOnHangup: Boolean = true,
    /** Folder (document tree URI) for downloads; blank = Download/BBSTerm. */
    val downloadFolder: String = "",
) {
    companion object {
        fun load(c: Context): Settings {
            val p = c.getSharedPreferences("settings", Context.MODE_PRIVATE)
            val d = Settings()
            return Settings(
                viewColumns = p.getInt("viewColumns", d.viewColumns),
                fitWideScreens = p.getBoolean("fitWideScreens", d.fitWideScreens),
                followModeSwitches = p.getBoolean("followModeSwitches", d.followModeSwitches),
                followCursor = p.getBoolean("followCursor", d.followCursor),
                font = p.getString("font", d.font) ?: d.font,
                smoothScaling = p.getBoolean("smoothScaling", d.smoothScaling),
                showKeyBar = p.getBoolean("showKeyBar", d.showKeyBar),
                showFunctionKeys = p.getBoolean("showFunctionKeys", d.showFunctionKeys),
                vibrateOnBell = p.getBoolean("vibrateOnBell", d.vibrateOnBell),
                keepScreenOn = p.getBoolean("keepScreenOn", d.keepScreenOn),
                iceColors = p.getBoolean("iceColors", d.iceColors),
                musicOnCsiM = p.getBoolean("musicOnCsiM", d.musicOnCsiM),
                playSounds = p.getBoolean("playSounds", d.playSounds),
                zmodemAutoStart = p.getBoolean("zmodemAutoStart", d.zmodemAutoStart),
                closeOnHangup = p.getBoolean("closeOnHangup", d.closeOnHangup),
                downloadFolder = p.getString("downloadFolder", d.downloadFolder) ?: "",
            )
        }

        fun save(c: Context, s: Settings) {
            c.getSharedPreferences("settings", Context.MODE_PRIVATE).edit()
                .putInt("viewColumns", s.viewColumns)
                .putBoolean("fitWideScreens", s.fitWideScreens)
                .putBoolean("followModeSwitches", s.followModeSwitches)
                .putBoolean("followCursor", s.followCursor)
                .putString("font", s.font)
                .putBoolean("smoothScaling", s.smoothScaling)
                .putBoolean("showKeyBar", s.showKeyBar)
                .putBoolean("showFunctionKeys", s.showFunctionKeys)
                .putBoolean("vibrateOnBell", s.vibrateOnBell)
                .putBoolean("keepScreenOn", s.keepScreenOn)
                .putBoolean("iceColors", s.iceColors)
                .putBoolean("musicOnCsiM", s.musicOnCsiM)
                .putBoolean("playSounds", s.playSounds)
                .putBoolean("zmodemAutoStart", s.zmodemAutoStart)
                .putBoolean("closeOnHangup", s.closeOnHangup)
                .putString("downloadFolder", s.downloadFolder)
                .apply()
        }
    }
}
