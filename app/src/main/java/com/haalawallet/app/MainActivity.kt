package com.haalawallet.app

import android.content.Context
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.lifecycle.lifecycleScope
import com.haalawallet.app.data.LedgerService
import com.haalawallet.app.data.db.HaalaDatabase
import com.haalawallet.app.data.prefs.AppPreferences
import com.haalawallet.app.domain.SystemWalletClock
import com.haalawallet.app.ui.HaalaApp
import com.haalawallet.app.ui.theme.HaalaTheme

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val clock = SystemWalletClock()
        val database = HaalaDatabase.create(applicationContext, clock = clock)
        val service = LedgerService(database, clock)
        val preferences = AppPreferences(applicationContext)

        setContent {
            val theme by preferences.theme.collectAsState(initial = "system")
            val systemDark = isSystemInDarkTheme()
            val darkTheme = when (theme) {
                "dark" -> true
                "light" -> false
                else -> systemDark
            }
            HaalaTheme(darkTheme = darkTheme) {
                HaalaApp(database = database, service = service, clock = clock, preferences = preferences)
            }
        }
    }
}
