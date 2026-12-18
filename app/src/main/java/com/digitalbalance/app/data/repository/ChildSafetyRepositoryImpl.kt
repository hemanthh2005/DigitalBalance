package com.digitalbalance.app.data.repository

import com.digitalbalance.app.data.local.dao.ProtectedAppDao
import com.digitalbalance.app.data.local.dao.SettingsDao
import com.digitalbalance.app.data.local.entity.ProtectedAppEntity
import com.digitalbalance.app.data.local.entity.SettingsEntity
import com.digitalbalance.app.domain.repository.ChildSafetyRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.withContext
import java.security.MessageDigest
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class ChildSafetyRepositoryImpl @Inject constructor(
    private val settingsDao: SettingsDao,
    private val protectedAppDao: ProtectedAppDao
) : ChildSafetyRepository {

    private val cacheLock = Any()

    @Volatile
    private var cachedChildModeEnabled: Boolean? = null

    @Volatile
    private var cachedProtectedPackages: MutableSet<String>? = null

    override fun getSettings(): Flow<SettingsEntity?> {
        return settingsDao.getSettings()
    }

    override fun getProtectedApps(): Flow<List<ProtectedAppEntity>> {
        return protectedAppDao.getAllProtectedApps()
    }

    override suspend fun toggleChildMode(enabled: Boolean): Boolean = withContext(Dispatchers.IO) {
        val currentSettings = settingsDao.getSettingsSync() ?: SettingsEntity()
        val updated = currentSettings.copy(childModeEnabled = enabled)
        settingsDao.updateSettings(updated)
        cachedChildModeEnabled = enabled
        return@withContext true
    }

    override suspend fun setGuardianPin(pin: String): Boolean = withContext(Dispatchers.IO) {
        if (pin.length < 4 || !pin.all { it.isDigit() }) return@withContext false
        val pinHash = createSaltedPinHash(pin)
        val currentSettings = settingsDao.getSettingsSync() ?: SettingsEntity()
        settingsDao.updateSettings(currentSettings.copy(guardianPinHash = pinHash))
        return@withContext true
    }

    override suspend fun verifyGuardianPin(pin: String): Boolean = withContext(Dispatchers.IO) {
        if (pin.length < 4 || !pin.all { it.isDigit() }) return@withContext false
        val currentSettings = settingsDao.getSettingsSync()
        val storedHash = currentSettings?.guardianPinHash ?: ""
        // Fail closed when no Guardian PIN has been configured
        if (storedHash.isBlank()) {
            return@withContext false
        }
        return@withContext verifyPinHash(pin, storedHash)
    }

    override suspend fun addProtectedApp(packageName: String, appName: String, limitMinutes: Int): Unit = withContext(Dispatchers.IO) {
        val entity = ProtectedAppEntity(
            packageName = packageName,
            appName = appName,
            isProtected = true,
            dailyLimitMinutes = limitMinutes,
            requiresAdultVerification = true
        )
        protectedAppDao.insertOrUpdateProtectedApp(entity)
        synchronized(cacheLock) {
            cachedProtectedPackages?.add(packageName)
        }
    }

    override suspend fun removeProtectedApp(packageName: String): Unit = withContext(Dispatchers.IO) {
        protectedAppDao.removeProtectedApp(packageName)
        synchronized(cacheLock) {
            cachedProtectedPackages?.remove(packageName)
        }
    }

    override suspend fun isAppProtected(packageName: String): Boolean {
        val modeEnabled = cachedChildModeEnabled
        val pkgSet = cachedProtectedPackages
        if (modeEnabled != null && pkgSet != null) {
            if (!modeEnabled) return false
            return synchronized(cacheLock) { pkgSet.contains(packageName) }
        }

        return withContext(Dispatchers.IO) {
            val settings = settingsDao.getSettingsSync()
            val enabled = settings?.childModeEnabled == true
            val activeApps = protectedAppDao.getActiveProtectedAppsSync().map { it.packageName }.toMutableSet()
            synchronized(cacheLock) {
                cachedChildModeEnabled = enabled
                cachedProtectedPackages = activeApps
                enabled && activeApps.contains(packageName)
            }
        }
    }

    private fun createSaltedPinHash(pin: String): String {
        val salt = ByteArray(16)
        java.security.SecureRandom().nextBytes(salt)
        val saltHex = salt.joinToString("") { "%02x".format(it) }
        val hashHex = pbkdf2Hash(pin, salt)
        return "$saltHex:$hashHex"
    }

    private fun verifyPinHash(pin: String, storedHash: String): Boolean {
        return if (storedHash.contains(":")) {
            val parts = storedHash.split(":", limit = 2)
            if (parts.size != 2) return false
            val salt = hexToBytes(parts[0]) ?: return false
            val computed = pbkdf2Hash(pin, salt, 65536)
            MessageDigest.isEqual(computed.toByteArray(), parts[1].toByteArray())
        } else {
            // Backward compatibility for previously saved PIN hashes using legacy salt
            val legacy = pbkdf2Hash(pin, "DigitalBalanceGuardianSalt2026".toByteArray(), 10000)
            MessageDigest.isEqual(legacy.toByteArray(), storedHash.toByteArray())
        }
    }

    private fun pbkdf2Hash(pin: String, salt: ByteArray, iterations: Int = 65536): String {
        val spec = PBEKeySpec(pin.toCharArray(), salt, iterations, 256)
        val factory = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
        val hash = factory.generateSecret(spec).encoded
        return hash.joinToString("") { "%02x".format(it) }
    }

    private fun hexToBytes(hex: String): ByteArray? {
        if (hex.length % 2 != 0) return null
        return try {
            ByteArray(hex.length / 2) { i ->
                hex.substring(i * 2, i * 2 + 2).toInt(16).toByte()
            }
        } catch (_: Exception) {
            null
        }
    }
}
