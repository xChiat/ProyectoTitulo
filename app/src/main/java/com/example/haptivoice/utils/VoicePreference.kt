package com.example.haptivoice.utils

import android.content.Context

// Preferencia del usuario: con Premium activo, puede elegir
// la voz local de Android (más rápida y sin internet).
object VoicePreference {

    private const val PREFS = "haptivoice_voice"
    private const val KEY_USE_PREMIUM = "use_premium_voice"

    fun usePremium(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(KEY_USE_PREMIUM, true)

    fun setUsePremium(context: Context, value: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_USE_PREMIUM, value)
            .apply()
    }
}