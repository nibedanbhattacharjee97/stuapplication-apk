package org.anudip.studentcare.data.local

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import org.anudip.studentcare.data.model.StudentSession
import org.anudip.studentcare.data.model.StudentType
import java.io.File

/**
 * Stores student session state using Android Keystore-backed AES-256
 * EncryptedSharedPreferences so tokens and PII are never persisted in plaintext.
 */
class SessionDataStore(private val context: Context) {

    private object Keys {
        const val TOKEN = "auth_token"
        const val EXPIRES_AT = "expires_at_epoch_ms"
        const val STUDENT_TYPE = "student_type"
        const val NAME = "student_name"
        const val STUDENT_ID = "student_id"
        const val MOBILE = "mobile_number"
        const val PIN_CODE = "pin_code"
        const val STATE = "state"
        const val LANGUAGE = "preferred_language"
    }

    private val encryptedPrefs: SharedPreferences by lazy {
        purgeLegacyPlaintextDataStore()
        val masterKey = MasterKey.Builder(context)
            .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
            .build()
        EncryptedSharedPreferences.create(
            context,
            ENCRYPTED_PREFS_NAME,
            masterKey,
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
        )
    }

    private val _sessionFlow = MutableStateFlow<StudentSession?>(null)
    val sessionFlow: Flow<StudentSession?> = _sessionFlow.asStateFlow()

    init {
        _sessionFlow.value = readSession()
    }

    private fun purgeLegacyPlaintextDataStore() {
        runCatching {
            val legacyFile = File(context.filesDir, "datastore/anudip_student_session.preferences_pb")
            if (legacyFile.exists()) {
                legacyFile.delete()
            }
        }
    }

    private fun readSession(): StudentSession? {
        return runCatching {
            val prefs = encryptedPrefs
            val token = prefs.getString(Keys.TOKEN, "").orEmpty()
            val expiresAt = prefs.getLong(Keys.EXPIRES_AT, 0L)
            val typeRaw = prefs.getString(Keys.STUDENT_TYPE, null)
            val name = prefs.getString(Keys.NAME, "").orEmpty()

            if (token.isBlank() || typeRaw.isNullOrBlank() || name.isBlank()) {
                null
            } else {
                val studentType = runCatching { StudentType.valueOf(typeRaw) }
                    .getOrDefault(StudentType.EXISTING_STUDENT)
                val session = StudentSession(
                    token = token,
                    expiresAtEpochMs = expiresAt,
                    studentType = studentType,
                    name = name,
                    studentId = prefs.getString(Keys.STUDENT_ID, "").orEmpty(),
                    mobileNumber = prefs.getString(Keys.MOBILE, "").orEmpty(),
                    pinCode = prefs.getString(Keys.PIN_CODE, "").orEmpty(),
                    state = prefs.getString(Keys.STATE, "").orEmpty(),
                    preferredLanguage = prefs.getString(Keys.LANGUAGE, "English") ?: "English"
                )
                if (session.isExpired()) {
                    prefs.edit().clear().apply()
                    null
                } else {
                    session
                }
            }
        }.getOrNull()
    }

    suspend fun saveSession(session: StudentSession) {
        withContext(Dispatchers.IO) {
            encryptedPrefs.edit()
                .putString(Keys.TOKEN, session.token)
                .putLong(Keys.EXPIRES_AT, session.expiresAtEpochMs)
                .putString(Keys.STUDENT_TYPE, session.studentType.name)
                .putString(Keys.NAME, session.name)
                .putString(Keys.STUDENT_ID, session.studentId)
                .putString(Keys.MOBILE, session.mobileNumber)
                .putString(Keys.PIN_CODE, session.pinCode)
                .putString(Keys.STATE, session.state)
                .putString(Keys.LANGUAGE, session.preferredLanguage)
                .apply()
            _sessionFlow.value = session
        }
    }

    suspend fun updatePreferredLanguage(language: String) {
        withContext(Dispatchers.IO) {
            encryptedPrefs.edit()
                .putString(Keys.LANGUAGE, language)
                .apply()
            _sessionFlow.value = readSession()
        }
    }

    suspend fun clearSession() {
        withContext(Dispatchers.IO) {
            encryptedPrefs.edit().clear().apply()
            _sessionFlow.value = null
        }
    }

    companion object {
        private const val ENCRYPTED_PREFS_NAME = "anudip_student_session_encrypted"
    }
}
