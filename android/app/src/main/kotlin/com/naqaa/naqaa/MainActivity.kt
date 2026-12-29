package com.naqaa.naqaa

import android.content.Intent
import android.os.Bundle
import com.naqaa.app.engine.NaqaaPlugin
import com.naqaa.app.engine.UpdatePlugin
import io.flutter.embedding.android.FlutterActivity
import io.flutter.embedding.engine.FlutterEngine

class MainActivity : FlutterActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // ملف أغنية/فيديو فُتح بـ«نقاء» أو شُورك إليه من تطبيق آخر
        NaqaaPlugin.handleIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        NaqaaPlugin.handleIntent(intent)
    }

    override fun configureFlutterEngine(flutterEngine: FlutterEngine) {
        super.configureFlutterEngine(flutterEngine)
        NaqaaPlugin.register(flutterEngine, this)
        UpdatePlugin.register(flutterEngine, this)
    }
}
