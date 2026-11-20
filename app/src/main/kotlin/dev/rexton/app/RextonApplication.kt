package dev.rexton.app

import android.app.Application

class RextonApplication : Application() {
    val diagnostics by lazy { DiagnosticsSession(this) }
}
