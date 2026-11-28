package com.edlflasher.app

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import com.edlflasher.app.ui.AppViewModel
import com.edlflasher.app.ui.EdlApp
import com.edlflasher.app.ui.EdlTheme

class MainActivity : ComponentActivity() {
    private val vm: AppViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            EdlTheme { EdlApp(vm) }
        }
    }

    override fun onResume() {
        super.onResume()
        vm.refreshDevices()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        vm.refreshDevices()
    }
}
