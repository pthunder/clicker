package dev.clicker.remote

/** The rooms this remote can drive. Each has its own Apple TV, TV and volume settings. */
enum class Room(val label: String) {
    DEN("Den"),
    LIVING_ROOM("Living Room"),
}

/**
 * What's being watched (or played) in the Living Room. Starting one turns on only the devices it
 * needs and switches the receiver to its input; the remote's keys then drive that device.
 *
 * [defaultInput] is the receiver input (Yamaha Extended Control id) used until one is chosen in
 * Settings; [nameHints] pick it automatically when the receiver's inputs have been renamed.
 */
enum class Activity(val label: String, val defaultInput: String, val usesTv: Boolean, val nameHints: List<String>) {
    XBOX("Xbox", "hdmi1", true, listOf("xbox")),
    APPLE_TV("Apple TV", "hdmi3", true, listOf("apple")),
    SWITCH("Switch 2", "hdmi4", true, listOf("switch", "nintendo")),
    BLURAY("Blu-ray", "hdmi2", true, listOf("blu", "bd", "panasonic", "disc")),
    RECORDS("Records", "phono", false, listOf("phono", "record", "turntable", "vinyl")),
    ;

    companion object {
        /**
         * The activity using the receiver's [input], or null if none does (AirPlay, say). When
         * two share an input, [current] wins.
         */
        fun forInput(input: String, current: Activity, inputOf: (Activity) -> String): Activity? =
            if (inputOf(current) == input) current else entries.firstOrNull { inputOf(it) == input }
    }
}
