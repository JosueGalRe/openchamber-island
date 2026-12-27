package io.github.josuegalre.island

import android.app.LocaleManager
import android.content.Context
import android.content.res.Configuration
import android.os.Build
import android.os.LocaleList
import androidx.core.content.edit
import java.util.Locale

internal enum class AppLanguage(val tag: String) {
    SYSTEM(""),
    ENGLISH("en"),
    SPANISH("es");

    companion object {
        fun fromTag(tag: String?): AppLanguage = when {
            tag.isNullOrBlank() -> SYSTEM
            tag.startsWith("es", ignoreCase = true) -> SPANISH
            tag.startsWith("en", ignoreCase = true) -> ENGLISH
            else -> SYSTEM
        }

        fun read(context: Context): AppLanguage {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                val locales = context.getSystemService(LocaleManager::class.java)?.applicationLocales
                if (locales != null && !locales.isEmpty) {
                    return fromTag(locales[0].toLanguageTag())
                }
                return SYSTEM
            }
            val prefs = context.getSharedPreferences("connection", Context.MODE_PRIVATE)
            return fromTag(prefs.getString("language", null))
        }

        fun apply(context: Context, language: AppLanguage) {
            val prefs = context.getSharedPreferences("connection", Context.MODE_PRIVATE)
            prefs.edit { putString("language", language.tag) }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                val manager = context.getSystemService(LocaleManager::class.java)
                manager?.applicationLocales = if (language == SYSTEM) {
                    LocaleList.getEmptyLocaleList()
                } else {
                    LocaleList.forLanguageTags(language.tag)
                }
            }
        }
    }
}

internal fun Context.localized(language: AppLanguage, baseConfig: Configuration = resources.configuration): Context {
    if (language == AppLanguage.SYSTEM) return this
    val locale = Locale.forLanguageTag(language.tag)
    val config = Configuration(baseConfig)
    config.setLocales(LocaleList(locale))
    return createConfigurationContext(config)
}
