package com.scanx.app

import android.app.Activity
import android.os.Bundle
import android.widget.ScrollView
import android.widget.TextView

class CrashActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val tv = TextView(this)
        tv.text = intent.getStringExtra("trace") ?: "No details"
        tv.setPadding(32, 64, 32, 32)
        tv.setTextIsSelectable(true)
        setContentView(ScrollView(this).apply { addView(tv) })
    }
}
