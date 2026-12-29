package com.naqaa.naqaa

import com.naqaa.app.engine.NaqaaPlugin
import io.flutter.embedding.android.FlutterActivity
import io.flutter.embedding.engine.FlutterEngine

class MainActivity : FlutterActivity() {
    override fun configureFlutterEngine(flutterEngine: FlutterEngine) {
        super.configureFlutterEngine(flutterEngine)
        NaqaaPlugin.register(flutterEngine, this)
    }
}
