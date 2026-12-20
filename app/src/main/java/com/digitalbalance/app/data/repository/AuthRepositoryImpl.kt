package com.digitalbalance.app.data.repository

import com.digitalbalance.app.data.local.dao.SettingsDao
import com.digitalbalance.app.data.local.dao.UserDao
import com.digitalbalance.app.data.local.entity.SettingsEntity
import com.digitalbalance.app.data.local.entity.UserEntity
import com.digitalbalance.app.domain.repository.AuthRepository
import com.digitalbalance.app.domain.repository.AuthResult
import com.digitalbalance.app.services.analytics.AppAnalyticsTracker
import com.google.firebase.FirebaseApp
import com.google.firebase.FirebaseNetworkException
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.FirebaseAuthException
import com.google.firebase.auth.UserProfileChangeRequest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Pure Kotlin input validation and Firebase error mapping (100% JVM unit-testable).
 */
object AuthInputAndErrorHelper {
    private val emailRegex = Regex("^[A-Za-z0-9+_.-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}$")

    fun validateLoginInputs(email: String, pass: String): String? {
        val trimmedEmail = email.trim()
        return when {
            trimmedEmail.isEmpty() || pass.isEmpty() -> "Please enter both email and password."
            !emailRegex.matches(trimmedEmail) -> "Enter a valid email address."
            else -> null
        }
    }

    fun validateSignUpInputs(email: String, pass: String, displayName: String): String? {
        val trimmedEmail = email.trim()
        return when {
            displayName.trim().length < 2 -> "Enter a guardian name (at least 2 characters)."
            !emailRegex.matches(trimmedEmail) -> "Enter a valid email address."
            pass.length < 6 -> "Password must be at least 6 characters."
            else -> null
        }
    }

    fun mapAuthErrorMessage(
        errorCode: String?,
        rawMessage: String?,
        isNetworkError: Boolean,
        isDemoConfig: Boolean
    ): String {
        if (isDemoConfig) {
            return "Firebase demo configuration active. Add your project's google-services.json in app/ before authenticating."
        }
        if (isNetworkError) {
            return "Network unavailable. Check your internet connection and try again."
        }
        return when (errorCode) {
            "ERROR_INVALID_EMAIL" -> "The email address format is invalid."
            "ERROR_WRONG_PASSWORD", "ERROR_INVALID_CREDENTIAL" -> "Incorrect email or password."
            "ERROR_USER_NOT_FOUND" -> "No account exists for this email address."
            "ERROR_USER_DISABLED" -> "This account has been disabled."
            "ERROR_EMAIL_ALREADY_IN_USE" -> "An account already exists with this email. Please sign in instead."
            "ERROR_WEAK_PASSWORD" -> "Choose a stronger password (at least 6 characters)."
            "ERROR_TOO_MANY_REQUESTS" -> "Too many attempts. Wait a moment before retrying."
            else -> rawMessage?.takeIf { !it.contains("API key not valid", ignoreCase = true) }
                ?: "Firebase API key not configured. Add valid google-services.json from Firebase Console."
        }
    }
}

@Singleton
class AuthRepositoryImpl @Inject constructor(
    private val userDao: UserDao,
    private val settingsDao: SettingsDao,
    private val analyticsTracker: AppAnalyticsTracker
) : AuthRepository {

    companion object {
        private const val AUTH_TIMEOUT_MS = 15_000L
    }

    private val repoScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val firebaseAuth: FirebaseAuth? by lazy {
        try {
            FirebaseAuth.getInstance()
        } catch (_: Exception) {
            null
        }
    }

    init {
        repoScope.launch {
            refreshAuthStateFromFirebase()
        }
    }

    override fun getCurrentUser(): Flow<UserEntity?> {
        return userDao.getCurrentUser()
    }

    override suspend fun refreshAuthStateFromFirebase() {
        withContext(Dispatchers.IO) {
            val currentFb = firebaseAuth?.currentUser
            val cachedUser = userDao.getCurrentUserSync()

            if (currentFb != null) {
                val syncedEntity = UserEntity(
                    uid = currentFb.uid,
                    email = currentFb.email.orEmpty(),
                    displayName = currentFb.displayName?.takeIf { it.isNotBlank() }
                        ?: currentFb.email?.substringBefore("@")
                        ?: "Guardian",
                    isGuardian = true
                )
                if (cachedUser == null || cachedUser.uid != syncedEntity.uid || cachedUser.email != syncedEntity.email) {
                    userDao.clearUser()
                    userDao.insertUser(syncedEntity)
                }
            } else if (cachedUser != null) {
                // Purge legacy mock/local-only accounts or stale cached sessions when FirebaseAuth is signed out
                userDao.clearUser()
            }
        }
    }

    override suspend fun login(email: String, pass: String): AuthResult = withContext(Dispatchers.IO) {
        val cleanEmail = email.trim()
        AuthInputAndErrorHelper.validateLoginInputs(cleanEmail, pass)?.let { err ->
            return@withContext AuthResult.Error(err)
        }

        val isDemo = isDemoFirebaseConfig()
        if (isDemo) {
            return@withContext AuthResult.Error(
                AuthInputAndErrorHelper.mapAuthErrorMessage(null, null, isNetworkError = false, isDemoConfig = true)
            )
        }

        val auth = firebaseAuth
            ?: return@withContext AuthResult.Error("Firebase Authentication service is unavailable.")

        return@withContext try {
            val result = withTimeout(AUTH_TIMEOUT_MS) {
                auth.signInWithEmailAndPassword(cleanEmail, pass).await()
            }
            val firebaseUser = result.user
                ?: return@withContext AuthResult.Error("Sign in failed: account details unavailable.")

            val userEntity = UserEntity(
                uid = firebaseUser.uid,
                email = firebaseUser.email ?: cleanEmail,
                displayName = firebaseUser.displayName?.takeIf { it.isNotBlank() }
                    ?: cleanEmail.substringBefore("@"),
                isGuardian = true
            )
            userDao.clearUser()
            userDao.insertUser(userEntity)
            analyticsTracker.logAccountAction("login_success")
            AuthResult.Success(userEntity)
        } catch (e: Exception) {
            val code = (e as? FirebaseAuthException)?.errorCode
            val isNet = e is FirebaseNetworkException
            AuthResult.Error(
                AuthInputAndErrorHelper.mapAuthErrorMessage(
                    errorCode = code,
                    rawMessage = e.localizedMessage,
                    isNetworkError = isNet,
                    isDemoConfig = isDemoFirebaseConfig()
                )
            )
        }
    }

    override suspend fun signUp(email: String, pass: String, displayName: String): AuthResult = withContext(Dispatchers.IO) {
        val cleanEmail = email.trim()
        val cleanName = displayName.trim()
        AuthInputAndErrorHelper.validateSignUpInputs(cleanEmail, pass, cleanName)?.let { err ->
            return@withContext AuthResult.Error(err)
        }

        if (isDemoFirebaseConfig()) {
            return@withContext AuthResult.Error(
                AuthInputAndErrorHelper.mapAuthErrorMessage(null, null, isNetworkError = false, isDemoConfig = true)
            )
        }

        val auth = firebaseAuth
            ?: return@withContext AuthResult.Error("Firebase Authentication service is unavailable.")

        return@withContext try {
            val result = withTimeout(AUTH_TIMEOUT_MS) {
                auth.createUserWithEmailAndPassword(cleanEmail, pass).await()
            }
            val firebaseUser = result.user
                ?: return@withContext AuthResult.Error("Registration failed: account details unavailable.")

            try {
                withTimeout(AUTH_TIMEOUT_MS) {
                    val profileReq = UserProfileChangeRequest.Builder()
                        .setDisplayName(cleanName)
                        .build()
                    firebaseUser.updateProfile(profileReq).await()
                }
            } catch (_: Exception) {
                // Account creation succeeded even if profile display-name update timed out.
            }

            val userEntity = UserEntity(
                uid = firebaseUser.uid,
                email = firebaseUser.email ?: cleanEmail,
                displayName = cleanName,
                isGuardian = true
            )
            userDao.clearUser()
            userDao.insertUser(userEntity)
            analyticsTracker.logAccountAction("signup_success")
            AuthResult.Success(userEntity)
        } catch (e: Exception) {
            val code = (e as? FirebaseAuthException)?.errorCode
            val isNet = e is FirebaseNetworkException
            AuthResult.Error(
                AuthInputAndErrorHelper.mapAuthErrorMessage(
                    errorCode = code,
                    rawMessage = e.localizedMessage,
                    isNetworkError = isNet,
                    isDemoConfig = isDemoFirebaseConfig()
                )
            )
        }
    }

    override suspend fun updateDisplayName(newName: String): AuthResult = withContext(Dispatchers.IO) {
        val cleanName = newName.trim()
        if (cleanName.length < 2) {
            return@withContext AuthResult.Error("Name must be at least 2 characters.")
        }
        val fbUser = firebaseAuth?.currentUser
            ?: return@withContext AuthResult.Error("Sign in to update your profile name.")

        return@withContext try {
            withTimeout(AUTH_TIMEOUT_MS) {
                val req = UserProfileChangeRequest.Builder().setDisplayName(cleanName).build()
                fbUser.updateProfile(req).await()
            }
            val current = userDao.getCurrentUserSync()
            val updated = UserEntity(
                uid = fbUser.uid,
                email = fbUser.email ?: current?.email.orEmpty(),
                displayName = cleanName,
                isGuardian = true
            )
            userDao.clearUser()
            userDao.insertUser(updated)
            analyticsTracker.logAccountAction("profile_name_updated")
            AuthResult.Success(updated)
        } catch (e: Exception) {
            AuthResult.Error(e.localizedMessage ?: "Unable to update profile name.")
        }
    }

    override suspend fun logout() = withContext(Dispatchers.IO) {
        try {
            firebaseAuth?.signOut()
        } catch (_: Exception) {
        }
        userDao.clearUser()
        val settings = settingsDao.getSettingsSync() ?: SettingsEntity()
        settingsDao.updateSettings(settings.copy(lastSyncTimestamp = 0L))
        analyticsTracker.logAccountAction("logout")
    }

    override suspend fun getFirebaseIdToken(): String? = withContext(Dispatchers.IO) {
        return@withContext try {
            firebaseAuth?.currentUser?.getIdToken(false)?.await()?.token
        } catch (_: Exception) {
            null
        }
    }

    override fun isDemoFirebaseConfig(): Boolean {
        return try {
            val opts = FirebaseApp.getInstance().options
            opts.projectId == "digitalbalance-demo" || opts.apiKey.startsWith("AIzaSyDemo")
        } catch (_: Exception) {
            false
        }
    }
}
