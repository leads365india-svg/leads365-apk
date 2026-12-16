package com.leads365.apk.network.auth

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey

class EncryptedTokenProvider(
    private val context: Context
) : TokenProvider {

    private var cachedPrefs: SharedPreferences? = null
    private val prefsLock = Any()

    private fun getPreferences(): SharedPreferences? = synchronized(prefsLock) {
        cachedPrefs ?: initPreferences().also { cachedPrefs = it }
    }

    private fun createEncryptedPreferences(): SharedPreferences {
        val masterKey = MasterKey.Builder(context)
            .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
            .build()

        return EncryptedSharedPreferences.create(
            context,
            ENCRYPTED_PREFS_NAME,
            masterKey,
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
        )
    }

    private fun clearCorruptedEncryptedPrefs(existingPrefs: SharedPreferences? = null) {
        synchronized(prefsLock) {
            cachedPrefs = null
            try {
                existingPrefs?.edit()?.clear()?.commit()
            } catch (_: Exception) {}
            try {
                if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.N) {
                    context.deleteSharedPreferences(ENCRYPTED_PREFS_NAME)
                } else {
                    context.getSharedPreferences(ENCRYPTED_PREFS_NAME, Context.MODE_PRIVATE)
                        .edit()
                        .clear()
                        .commit()
                }
            } catch (_: Exception) {}
        }
    }

    private fun initPreferences(): SharedPreferences? {
        return try {
            createEncryptedPreferences()
        } catch (e: Exception) {
            if (!com.leads365.apk.BuildConfig.DEBUG) {
                android.util.Log.e(
                    "EncryptedTokenProvider",
                    "EncryptedSharedPreferences unavailable in release; clearing corrupted prefs for clean re-login: ${e.message}"
                )
                clearCorruptedEncryptedPrefs()
                return try {
                    createEncryptedPreferences()
                } catch (retryErr: Exception) {
                    android.util.Log.e(
                        "EncryptedTokenProvider",
                        "EncryptedSharedPreferences recovery failed in release; refusing plaintext fallback: ${retryErr.message}"
                    )
                    null
                }
            }
            android.util.Log.w("EncryptedTokenProvider", "Keystore initialization fallback (DEBUG only): ${e.message}")
            context.getSharedPreferences(FALLBACK_PREFS_NAME, Context.MODE_PRIVATE)
        }
    }

    private fun safeGetString(key: String, defaultValue: String? = null): String? {
        val currentPrefs = getPreferences() ?: return defaultValue
        return try {
            currentPrefs.getString(key, defaultValue)
        } catch (e: Exception) {
            if (!com.leads365.apk.BuildConfig.DEBUG) {
                android.util.Log.e(
                    "EncryptedTokenProvider",
                    "EncryptedSharedPreferences read failed in release; clearing corrupted prefs for safe re-login: ${e.message}"
                )
                clearCorruptedEncryptedPrefs(currentPrefs)
                return defaultValue
            }
            android.util.Log.w("EncryptedTokenProvider", "Error reading key from encrypted prefs (DEBUG only): ${e.message}")
            try {
                context.getSharedPreferences(FALLBACK_PREFS_NAME, Context.MODE_PRIVATE).getString(key, defaultValue)
            } catch (ignored: Exception) {
                defaultValue
            }
        }
    }

    private fun safeEdit(block: SharedPreferences.Editor.() -> Unit) {
        val currentPrefs = getPreferences() ?: return
        try {
            val editor = currentPrefs.edit()
            editor.block()
            val committed = editor.commit()
            if (!committed) {
                editor.apply()
            }
        } catch (e: Exception) {
            if (!com.leads365.apk.BuildConfig.DEBUG) {
                android.util.Log.e(
                    "EncryptedTokenProvider",
                    "EncryptedSharedPreferences write failed in release; clearing corrupted prefs: ${e.message}"
                )
                clearCorruptedEncryptedPrefs(currentPrefs)
                return
            }
            android.util.Log.e("EncryptedTokenProvider", "Encrypted prefs commit failed, writing to DEBUG fallback: ${e.message}")
            try {
                val fallbackEditor = context.getSharedPreferences(FALLBACK_PREFS_NAME, Context.MODE_PRIVATE).edit()
                fallbackEditor.block()
                fallbackEditor.commit()
            } catch (ignored: Exception) {
            }
        }
    }

    override fun getAccessToken(): String? = safeGetString(KEY_ACCESS_TOKEN, null)

    override fun getRefreshToken(): String? = safeGetString(KEY_REFRESH_TOKEN, null)

    override fun saveTokens(accessToken: String, refreshToken: String) {
        safeEdit {
            putString(KEY_ACCESS_TOKEN, accessToken)
            putString(KEY_REFRESH_TOKEN, refreshToken)
        }
    }

    fun saveSessionInfo(
        userId: String,
        userName: String,
        userEmail: String,
        agencyName: String?,
        agencyAccountId: String?
    ) {
        safeEdit {
            putString(KEY_USER_ID, userId)
            putString(KEY_USER_NAME, userName)
            putString(KEY_USER_EMAIL, userEmail)
            putString(KEY_AGENCY_NAME, agencyName)
            putString(KEY_AGENCY_ACCOUNT_ID, agencyAccountId)
        }
    }

    fun saveDeviceId(deviceId: String) {
        safeEdit {
            putString(KEY_DEVICE_ID, deviceId)
        }
    }

    fun getDeviceId(): String? = safeGetString(KEY_DEVICE_ID, null)

    override fun getAgencyAccountId(): String? = safeGetString(KEY_AGENCY_ACCOUNT_ID, null)

    fun getOrCreateInstallId(): String {
        val existing = safeGetString(KEY_INSTALL_ID, null)
        if (!existing.isNullOrBlank()) return existing
        val newId = "inst_" + java.util.UUID.randomUUID().toString().replace("-", "").take(12)
        safeEdit {
            putString(KEY_INSTALL_ID, newId)
        }
        return newId
    }

    override fun getDeviceIdOrInstallId(): String = getDeviceId() ?: getOrCreateInstallId()

    fun saveFcmToken(token: String) {
        safeEdit {
            putString(KEY_FCM_TOKEN, token)
        }
    }

    fun getFcmToken(): String? = safeGetString(KEY_FCM_TOKEN, null)

    fun clearFcmToken() {
        safeEdit {
            remove(KEY_FCM_TOKEN)
        }
    }

    fun getUserId(): String? = safeGetString(KEY_USER_ID, null)
    fun getUserName(): String? = safeGetString(KEY_USER_NAME, null)
    fun getUserEmail(): String? = safeGetString(KEY_USER_EMAIL, null)
    fun getAgencyName(): String? = safeGetString(KEY_AGENCY_NAME, null)

    override fun getActiveWorkspaceId(): String? = safeGetString(KEY_ACTIVE_WORKSPACE_ID, null)

    override fun saveActiveWorkspaceId(workspaceId: String?) {
        safeEdit {
            if (workspaceId != null) {
                putString(KEY_ACTIVE_WORKSPACE_ID, workspaceId)
            } else {
                remove(KEY_ACTIVE_WORKSPACE_ID)
            }
        }
    }

    override fun getWorkspaces(): List<com.leads365.apk.network.models.WorkspaceDto>? {
        val raw = safeGetString(KEY_WORKSPACES_JSON, null) ?: return null
        return try {
            val array = org.json.JSONArray(raw)
            val list = mutableListOf<com.leads365.apk.network.models.WorkspaceDto>()
            for (i in 0 until array.length()) {
                val obj = array.getJSONObject(i)
                list.add(
                    com.leads365.apk.network.models.WorkspaceDto(
                        id = obj.getString("id"),
                        name = obj.getString("name"),
                        slug = if (obj.has("slug") && !obj.isNull("slug")) obj.getString("slug") else null,
                        isDefault = obj.optBoolean("isDefault", false),
                        role = if (obj.has("role") && !obj.isNull("role")) obj.getString("role") else null
                    )
                )
            }
            list
        } catch (e: Exception) {
            null
        }
    }

    override fun saveWorkspaces(workspaces: List<com.leads365.apk.network.models.WorkspaceDto>?) {
        safeEdit {
            if (workspaces != null) {
                val array = org.json.JSONArray()
                workspaces.forEach { ws ->
                    val obj = org.json.JSONObject()
                    obj.put("id", ws.id)
                    obj.put("name", ws.name)
                    obj.put("slug", ws.slug)
                    obj.put("isDefault", ws.isDefault)
                    obj.put("role", ws.role)
                    array.put(obj)
                }
                putString(KEY_WORKSPACES_JSON, array.toString())
            } else {
                remove(KEY_WORKSPACES_JSON)
            }
        }
    }

    override fun clearTokens() {
        safeEdit {
            remove(KEY_ACCESS_TOKEN)
            remove(KEY_REFRESH_TOKEN)
            remove(KEY_ACTIVE_WORKSPACE_ID)
            remove(KEY_WORKSPACES_JSON)
        }
        try {
            context.getSharedPreferences(FALLBACK_PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .remove(KEY_ACCESS_TOKEN)
                .remove(KEY_REFRESH_TOKEN)
                .remove(KEY_ACTIVE_WORKSPACE_ID)
                .remove(KEY_WORKSPACES_JSON)
                .apply()
        } catch (_: Exception) {}
    }

    fun clearAllSession() {
        safeEdit {
            remove(KEY_ACCESS_TOKEN)
            remove(KEY_REFRESH_TOKEN)
            remove(KEY_USER_ID)
            remove(KEY_USER_NAME)
            remove(KEY_USER_EMAIL)
            remove(KEY_AGENCY_NAME)
            remove(KEY_AGENCY_ACCOUNT_ID)
            remove(KEY_DEVICE_ID)
            remove(KEY_FCM_TOKEN)
            remove(KEY_ACTIVE_WORKSPACE_ID)
            remove(KEY_WORKSPACES_JSON)
            // KEY_INSTALL_ID is intentionally preserved across sessions
        }
        try {
            val fallback = context.getSharedPreferences(FALLBACK_PREFS_NAME, Context.MODE_PRIVATE)
            fallback.edit()
                .remove(KEY_ACCESS_TOKEN)
                .remove(KEY_REFRESH_TOKEN)
                .remove(KEY_USER_ID)
                .remove(KEY_USER_NAME)
                .remove(KEY_USER_EMAIL)
                .remove(KEY_AGENCY_NAME)
                .remove(KEY_AGENCY_ACCOUNT_ID)
                .remove(KEY_DEVICE_ID)
                .remove(KEY_FCM_TOKEN)
                .remove(KEY_ACTIVE_WORKSPACE_ID)
                .remove(KEY_WORKSPACES_JSON)
                .apply()
        } catch (ignored: Exception) {}
    }

    companion object {
        private const val ENCRYPTED_PREFS_NAME = "leads365_encrypted_auth"
        private const val FALLBACK_PREFS_NAME = "leads365_auth_fallback"
        private const val KEY_ACCESS_TOKEN = "key_access_token"
        private const val KEY_REFRESH_TOKEN = "key_refresh_token"
        private const val KEY_USER_ID = "key_user_id"
        private const val KEY_USER_NAME = "key_user_name"
        private const val KEY_USER_EMAIL = "key_user_email"
        private const val KEY_AGENCY_NAME = "key_agency_name"
        private const val KEY_AGENCY_ACCOUNT_ID = "key_agency_account_id"
        private const val KEY_DEVICE_ID = "key_device_id"
        private const val KEY_INSTALL_ID = "key_install_id"
        private const val KEY_FCM_TOKEN = "key_fcm_token"
        private const val KEY_ACTIVE_WORKSPACE_ID = "key_active_workspace_id"
        private const val KEY_WORKSPACES_JSON = "key_workspaces_json"
    }
}
