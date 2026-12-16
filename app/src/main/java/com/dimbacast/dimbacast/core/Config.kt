package com.dimbacast.dimbacast.core

/** App config — leaf file, safe to import from anywhere. */
object AppConfig {
    /**
     * Central debug switch. true: API failures fall back to a bundled sample match and
     * debug-only conveniences stay on. MUST be false before shipping.
     */
    var debug: Boolean = true

    /** Seconds a camera replay covers. Must match the server and the encoder's replay buffer. */
    const val REPLAY_SECONDS = 20

    /** How many events the history keeps (the UI promises at least 10). */
    const val HISTORY_LIMIT = 50

    /** Goals are match events, so a delegate holding "Match events" can log goals. */
    const val DELEGATE_CAN_LOG_GOALS = true
}
