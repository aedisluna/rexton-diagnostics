package dev.rexton.app

import dev.rexton.core.KwpReading

// A compact tile must not resurrect stale/invalid numbers or turn missing data into zero.
internal fun kwpTileValue(reading: KwpReading, connected: Boolean, recordingPlayback: Boolean = false): Double? =
    reading.value.takeIf { (connected || recordingPlayback) && reading.status=="CANDIDATE_VALUE" }
