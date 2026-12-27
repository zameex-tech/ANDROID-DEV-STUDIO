package com.haalawallet.app.data.prefs

import android.content.Context
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

private val Context.appDataStore by preferencesDataStore(name = "haala_settings")

private val THEME = stringPreferencesKey("theme")
private val WHATSAPP = booleanPreferencesKey("whatsapp_enabled")
private val LANGUAGE = stringPreferencesKey("language")
private val REPORT_ALL_PEOPLE = booleanPreferencesKey("report_all_people")

class AppPreferences(private val context: Context) {
    val theme: Flow<String> = context.appDataStore.data.map { it[THEME] ?: "system" }
    val whatsappEnabled: Flow<Boolean> = context.appDataStore.data.map { it[WHATSAPP] ?: false }
    val language: Flow<String> = context.appDataStore.data.map { it[LANGUAGE] ?: "Simple English" }
    val reportAllPeople: Flow<Boolean> = context.appDataStore.data.map { it[REPORT_ALL_PEOPLE] ?: false }

    suspend fun setTheme(value: String) = context.appDataStore.edit { it[THEME] = value }
    suspend fun setWhatsappEnabled(value: Boolean) = context.appDataStore.edit { it[WHATSAPP] = value }
    suspend fun setLanguage(value: String) = context.appDataStore.edit { it[LANGUAGE] = value }
    suspend fun setReportAllPeople(value: Boolean) = context.appDataStore.edit { it[REPORT_ALL_PEOPLE] = value }
}
