package com.wallisland.island

import android.content.Context
import android.content.SharedPreferences

/** All user settings in one place. Every value has a sensible default so the island works out of the box. */
class Prefs(context: Context) {
    val sp: SharedPreferences = context.applicationContext.getSharedPreferences("island", Context.MODE_PRIVATE)

    init {
        // Each default-size change (v2-v4) clears saved sizes once. Drop sizes saved by older builds once, so existing
        // installs pick up the new size too; the sliders still work as before afterwards.
        if (!sp.getBoolean("size_v4", false)) {
            sp.edit().remove("width").remove("height").putBoolean("size_v4", true).apply()
        }
    }

    var enabled by bool(KEY_ENABLED, true)

    var showMedia by bool("show_media", true)
    var showNotifications by bool("show_notifications", true)
    var showCharging by bool("show_charging", true)
    var showRinger by bool("show_ringer", true)
    var showIdle by bool("show_idle", true)

    var hideFullscreen by bool("hide_fullscreen", true)
    var hideLandscape by bool("hide_landscape", true)
    var haptics by bool("haptics", true)

    /** Vibration style per kind: names of Haptics.Style. */
    var hapticTouch: String
        get() = sp.getString("haptic_touch", "SOFT") ?: "SOFT"
        set(v) = sp.edit().putString("haptic_touch", v).apply()
    var hapticNotice: String
        get() = sp.getString("haptic_notice", "SOFT") ?: "SOFT"
        set(v) = sp.edit().putString("haptic_notice", v).apply()
    var hapticAlert: String
        get() = sp.getString("haptic_alert", "SHARP") ?: "SHARP"
        set(v) = sp.edit().putString("haptic_alert", v).apply()
    var dotArt by bool("dot_art", true)
    var dotColor by bool("dot_color", true)
    var autoAlign by bool("auto_align", true)
    var hideWhileCapturing by bool("hide_capturing", true)

    /** The island's own countdown length (ms, for its draining dots) and stopwatch start (wall clock, 0 = off). */
    var timerTotal by long("timer_total", 0L)
    var stopwatchStart by long("stopwatch_start", 0L)

    /** The long-press panel's buttons, in order (names of IslandView.Quick), five at most. */
    var quickButtons: String
        get() = sp.getString("quick_buttons", null) ?: IslandView.Quick.DEFAULT.joinToString(",") { it.name }
        set(v) = sp.edit().putString("quick_buttons", v).apply()

    /** Steps in the double-tap peek: the goal, and the counter reading today started from. */
    var showSteps by bool("show_steps", true)

    /** Google AI (Gemini) key from aistudio.google.com, and the model picked for it. */
    var geminiKey: String
        get() = sp.getString("gemini_key", "") ?: ""
        set(v) = sp.edit().putString("gemini_key", v.trim()).apply()
    var geminiModel: String
        get() = sp.getString("gemini_model_v2", "") ?: ""
        set(v) = sp.edit().putString("gemini_model_v2", v).apply()
    var geminiModelAt by long("gemini_model_v2_at", 0L)

    /** Groq key from console.groq.com/keys, and the model picked for it. */
    var groqKey: String
        get() = sp.getString("groq_key", "") ?: ""
        set(v) = sp.edit().putString("groq_key", v.trim()).apply()
    var groqModel: String
        get() = sp.getString("groq_model_v2", "") ?: ""
        set(v) = sp.edit().putString("groq_model_v2", v).apply()
    var groqModelAt by long("groq_model_v2_at", 0L)

    /** Use the bigger, pricier model (GPT-OSS 120B, Gemini Flash) instead of the cheapest good one. */
    var aiSmart by bool("ai_smart", false)

    /** Which AI answers when both keys are saved: "groq" or "gemini". Empty: Groq if it has a key. */
    var aiProvider: String
        get() = sp.getString("ai_provider", "") ?: ""
        set(v) = sp.edit().putString("ai_provider", v).apply()

    /** The assistant reads answers, confirmations and found songs aloud. */
    var speakAnswers by bool("speak_answers", true)

    /** With a Groq key: a natural voice (Groq's Orpheus) instead of the phone's text-to-speech. */
    var naturalVoice by bool("natural_voice", true)
    var naturalVoiceName: String
        get() = sp.getString("natural_voice_name", "hannah") ?: "hannah"
        set(v) = sp.edit().putString("natural_voice_name", v).apply()

    /** The phone text-to-speech voice picked in Settings (by name); empty for the best installed one. */
    var phoneVoice: String
        get() = sp.getString("phone_voice", "") ?: ""
        set(v) = sp.edit().putString("phone_voice", v).apply()

    /** Understand what's said with Groq's Whisper (better with accents) instead of the phone's recogniser. */
    var whisperListen by bool("whisper_listen", true)

    /** Things you've said to the assistant that it understood, newest first: primes Whisper with your words. */
    var heardPhrases: String
        get() = sp.getString("heard_phrases", "") ?: ""
        set(v) = sp.edit().putString("heard_phrases", v).apply()

    /** After answering, listen once more for a follow-up ("and tomorrow?") without the wake word. */
    var followUp by bool("follow_up", true)

    /** With a Groq key: confirm each wake with Whisper before opening, which stops false wakes. */
    var wakeVerify by bool("wake_verify", true)

    /** How readily the trained wake word fires: 0 strict, 1 normal, 2 relaxed. */
    var wakeSensitivity: Int
        get() = sp.getInt("wake_sensitivity", 1)
        set(v) = sp.edit().putInt("wake_sensitivity", v).apply()

    /** Say the assistant's name to wake it (while the screen is on). */
    var wakeWord by bool("wake_word", false)
    var wakeName: String
        get() = (sp.getString("wake_name", "Emma") ?: "Emma").ifBlank { "Emma" }
        set(v) = sp.edit().putString("wake_name", v.trim()).apply()

    /** Talk to the island / song ID inside the island itself, rather than in a card on screen. */
    var voiceInIsland by bool("voice_in_island", true)

    /** AI reply suggestions and summaries, and translation, for notifications (need an AI key). */
    var aiReplies by bool("ai_replies", true)

    /** One-line summaries of long messages and busy chats. Off by default: it's the most frequent request. */
    var aiSummaries by bool("ai_summaries", false)
    var aiTranslate by bool("ai_translate", true)

    /** Optional AudD token for song recognition (a few tries a day work without one). */
    var auddToken: String
        get() = sp.getString("audd_token", "") ?: ""
        set(v) = sp.edit().putString("audd_token", v.trim()).apply()

    /** A dot-matrix creature living in the idle pill. */
    var dotPet by bool("dot_pet", true)

    /** Swipe the idle pill left for Back, right for the last app; triple-tap for the torch. */
    var pillGestures by bool("pill_gestures", true)

    /** Car mode when connected to the car's Bluetooth or Android Auto. */
    var carMode by bool("car_mode", true)

    /** A short note pinned to the island (empty = none). */
    var pinnedNote: String
        get() = sp.getString("pinned_note", "") ?: ""
        set(v) = sp.edit().putString("pinned_note", v).apply()

    /** Two things at once: the second gets its own bubble beside the pill. */
    var splitIsland by bool("split_island", true)
    var stepGoal by int("step_goal", 10_000)
    var stepDay by int("step_day", 0)
    var stepBase by long("step_base", 0L)

    /** Weather beside the time in the double-tap peek, and the rough spot it's for. */
    var showWeather by bool("show_weather", true)
    var weatherLat: String
        get() = sp.getString("weather_lat", "") ?: ""
        set(v) = sp.edit().putString("weather_lat", v).apply()
    var weatherLon: String
        get() = sp.getString("weather_lon", "") ?: ""
        set(v) = sp.edit().putString("weather_lon", v).apply()

    /** Turn off the system's own pop-up banners while the island shows notifications (needs an adb grant). */
    var replacePopups by bool("replace_popups", false)

    /** Set while it was the island that turned system pop-ups off, so only it turns them back on. */
    var popupsOffByUs by bool("popups_off_by_us", false)
    var showLive by bool("show_live", true)
    var showUnlock by bool("show_unlock", true)
    var showBuds by bool("show_buds", true)
    var volumeInIsland by bool("volume_island", true)
    var showToggleChanges by bool("show_toggle_changes", true)
    var edgeLight by bool("edge_light", true)
    var showEvents by bool("show_events", true)

    /** Essential Key remap: the learned key code (-1 = not learned) and what short/long presses do. */
    var essentialKey by int("essential_key", -1)

    /**
     * The key's hardware scan code. Nothing's Essential Key has no standard key code (it arrives as
     * KEYCODE_UNKNOWN), so it's recognised by this instead. -1 = not learned.
     */
    var essentialScan by int("essential_scan", -1)

    /** Close Essential Space when the Essential Key opens it (Nothing OS opens it before apps can stop it). */
    var closeEssentialSpace by bool("close_essential_space", true)

    /** The app that opens when the key is pressed, spotted while learning. Empty = not seen yet. */
    var essentialSpacePkg: String
        get() = sp.getString("essential_space_pkg", "") ?: ""
        set(v) = sp.edit().putString("essential_space_pkg", v).apply()
    var essentialShort: String
        get() = sp.getString("essential_short", KeyAction.DEFAULT.name) ?: KeyAction.DEFAULT.name
        set(v) = sp.edit().putString("essential_short", v).apply()
    var essentialLong: String
        get() = sp.getString("essential_long", KeyAction.DEFAULT.name) ?: KeyAction.DEFAULT.name
        set(v) = sp.edit().putString("essential_long", v).apply()
    var essentialShortApp: String
        get() = sp.getString("essential_short_app", "") ?: ""
        set(v) = sp.edit().putString("essential_short_app", v).apply()
    var essentialLongApp: String
        get() = sp.getString("essential_long_app", "") ?: ""
        set(v) = sp.edit().putString("essential_long_app", v).apply()

    /** Wall-clock end of a running focus timer, or 0. */
    var focusEnd: Long
        get() = sp.getLong("focus_end", 0L)
        set(v) = sp.edit().putLong("focus_end", v).apply()

    /** Accent colour (ARGB). */
    var accent by int("accent", Look.RED)

    /** Packages whose notifications never open the island. */
    var blockedApps: Set<String>
        get() = sp.getStringSet("blocked_apps", emptySet()) ?: emptySet()
        set(value) = sp.edit().putStringSet("blocked_apps", HashSet(value)).apply()

    /** Background opacity of the island, in percent. */
    var opacity by int("opacity", DEFAULT_OPACITY)

    /** See-through everywhere, the status-bar strip included (otherwise that strip stays nearly solid). */
    var glassAllOver by bool("glass_all_over", true)

    /** Idle pill size in dp. */
    var width by int("width", DEFAULT_WIDTH)
    var height by int("height", DEFAULT_HEIGHT)

    /** Fine-tuning on top of the auto camera alignment, in dp. */
    var offsetX by int("offset_x", DEFAULT_OFFSET_X)
    var offsetY by int("offset_y", DEFAULT_OFFSET_Y)

    /**
     * The front camera as measured by the settings screen, in px of a display [cameraScreenW] wide.
     * A fallback for when the service can't read the cut-out itself.
     */
    var cameraX by int("camera_x", -1)
    var cameraY by int("camera_y", -1)
    var cameraScreenW by int("camera_screen_w", -1)

    /** How long a notification stays open, in seconds. */
    var noticeSeconds by int("notice_seconds", DEFAULT_NOTICE_SECONDS)

    private fun long(key: String, def: Long) = object : kotlin.properties.ReadWriteProperty<Any?, Long> {
        override fun getValue(thisRef: Any?, property: kotlin.reflect.KProperty<*>) = sp.getLong(key, def)
        override fun setValue(thisRef: Any?, property: kotlin.reflect.KProperty<*>, value: Long) {
            sp.edit().putLong(key, value).apply()
        }
    }

    private fun bool(key: String, def: Boolean) = object : kotlin.properties.ReadWriteProperty<Any?, Boolean> {
        override fun getValue(thisRef: Any?, property: kotlin.reflect.KProperty<*>) = sp.getBoolean(key, def)
        override fun setValue(thisRef: Any?, property: kotlin.reflect.KProperty<*>, value: Boolean) {
            sp.edit().putBoolean(key, value).apply()
        }
    }

    private fun int(key: String, def: Int) = object : kotlin.properties.ReadWriteProperty<Any?, Int> {
        override fun getValue(thisRef: Any?, property: kotlin.reflect.KProperty<*>) = sp.getInt(key, def)
        override fun setValue(thisRef: Any?, property: kotlin.reflect.KProperty<*>, value: Int) {
            sp.edit().putInt(key, value).apply()
        }
    }

    companion object {
        const val KEY_ENABLED = "enabled"

        /** Tuned by hand on a Nothing Phone (3a): a chunky pill that sits right on the camera. */
        const val DEFAULT_WIDTH = 101
        const val DEFAULT_HEIGHT = 33
        const val DEFAULT_OFFSET_X = 17
        const val DEFAULT_OFFSET_Y = 0
        const val DEFAULT_NOTICE_SECONDS = 5
        const val DEFAULT_OPACITY = 85
    }
}
