package com.cryptobot.app.data

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey

/**
 * R421 «ENGINE-CORE»: Android-сборка бэкендов Prefs.
 * Логика создания перенесена из бывшего конструктора Prefs без изменений:
 * EncryptedSharedPreferences (secure) + обычные SharedPreferences (plain),
 * флаг insecure_storage при сломанном Keystore — как раньше, гейт LIVE жив.
 */
object PrefsAndroid {

    fun from(context: Context): Prefs {
        val masterKey by lazy {
            MasterKey.Builder(context)
                .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
                .build()
        }

        val secure: SharedPreferences = runCatching {
            EncryptedSharedPreferences.create(
                context,
                "secure_prefs",
                masterKey,
                EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
            )
        }.getOrElse {
            // Keystore/шифрование повреждено: удаляем битое хранилище и
            // пробуем заново; при повторном сбое — обычные SharedPreferences.
            context.deleteSharedPreferences("secure_prefs")
            runCatching {
                EncryptedSharedPreferences.create(
                    context,
                    "secure_prefs",
                    masterKey,
                    EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                    EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
                )
            }.getOrElse {
                // Keystore недоступен — ключи лягут в НЕзашифрованный файл.
                // Фиксируем факт: LIVE-торговля при этом запрещена.
                context.getSharedPreferences("engine_prefs", Context.MODE_PRIVATE)
                    .edit().putBoolean("insecure_storage", true).apply()
                context.getSharedPreferences("secure_prefs_fallback", Context.MODE_PRIVATE)
            }
        }

        val plain: SharedPreferences =
            context.getSharedPreferences("engine_prefs", Context.MODE_PRIVATE)

        return Prefs(SharedPreferencesKvStore(secure), SharedPreferencesKvStore(plain))
    }
}
