package com.example.stereoremote

/** State shared between the player service and the player screen (both live in the same process on the stereo phone). */
object Shared {
    @Volatile var analyzerOn = false       // switched by the remote's toggle
    @Volatile var analyzerShown = false    // true while the stereo phone really shows the display
    @Volatile var service: PlayerService? = null
}
