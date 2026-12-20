package com.digitalbalance.app.ui.screens.profile

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.digitalbalance.app.data.local.entity.UserEntity
import com.digitalbalance.app.data.remote.CloudSyncSummary
import com.digitalbalance.app.data.remote.SyncOperationResult
import com.digitalbalance.app.domain.repository.AuthRepository
import com.digitalbalance.app.domain.repository.AuthResult
import com.digitalbalance.app.domain.repository.ChildSafetyRepository
import com.digitalbalance.app.domain.repository.CloudSyncRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import javax.inject.Inject

data class ProfileUiState(
    val isLoading: Boolean = true,
    val currentUser: UserEntity? = null,
    val isDemoFirebaseConfig: Boolean = false,
    val syncSummary: CloudSyncSummary = CloudSyncSummary(),
    val childModeEnabled: Boolean = false,
    val protectedAppsCount: Int = 0,
    val isUpdatingName: Boolean = false,
    val isSigningOut: Boolean = false,
    val feedbackMessage: String? = null,
    val errorMessage: String? = null
)

@HiltViewModel
class ProfileViewModel @Inject constructor(
    private val authRepository: AuthRepository,
    private val cloudSyncRepository: CloudSyncRepository,
    private val childSafetyRepository: ChildSafetyRepository
) : ViewModel() {

    private val _uiState = MutableStateFlow(ProfileUiState())
    val uiState: StateFlow<ProfileUiState> = _uiState.asStateFlow()

    init {
        viewModelScope.launch {
            authRepository.refreshAuthStateFromFirebase()
            cloudSyncRepository.refreshStatus()
        }
        viewModelScope.launch {
            authRepository.getCurrentUser().collect { user ->
                _uiState.value = _uiState.value.copy(
                    isLoading = false,
                    currentUser = user,
                    isDemoFirebaseConfig = authRepository.isDemoFirebaseConfig()
                )
                cloudSyncRepository.refreshStatus()
            }
        }
        viewModelScope.launch {
            cloudSyncRepository.syncSummary.collect { summary ->
                _uiState.value = _uiState.value.copy(syncSummary = summary)
            }
        }
        viewModelScope.launch {
            childSafetyRepository.getSettings().collect { settings ->
                _uiState.value = _uiState.value.copy(
                    childModeEnabled = settings?.childModeEnabled == true
                )
            }
        }
        viewModelScope.launch {
            childSafetyRepository.getProtectedApps().collect { apps ->
                _uiState.value = _uiState.value.copy(
                    protectedAppsCount = apps.count { it.isProtected }
                )
            }
        }
    }

    fun syncNow() {
        viewModelScope.launch {
            _uiState.value = _uiState.value.copy(feedbackMessage = null, errorMessage = null)
            when (val res = cloudSyncRepository.syncAllUserData(manualTrigger = true)) {
                is SyncOperationResult.Success -> {
                    _uiState.value = _uiState.value.copy(
                        feedbackMessage = "Cloud sync complete (${res.syncedItems} items updated)."
                    )
                }
                is SyncOperationResult.Failed -> {
                    _uiState.value = _uiState.value.copy(errorMessage = res.message)
                }
            }
        }
    }

    fun updateDisplayName(newName: String) {
        if (_uiState.value.isUpdatingName) return
        viewModelScope.launch {
            _uiState.value = _uiState.value.copy(isUpdatingName = true, errorMessage = null, feedbackMessage = null)
            when (val res = authRepository.updateDisplayName(newName)) {
                is AuthResult.Success -> {
                    cloudSyncRepository.syncAllUserData(manualTrigger = false)
                    _uiState.value = _uiState.value.copy(
                        isUpdatingName = false,
                        feedbackMessage = "Profile name updated."
                    )
                }
                is AuthResult.Error -> {
                    _uiState.value = _uiState.value.copy(
                        isUpdatingName = false,
                        errorMessage = res.message
                    )
                }
            }
        }
    }

    fun signOut() {
        if (_uiState.value.isSigningOut) return
        viewModelScope.launch {
            _uiState.value = _uiState.value.copy(isSigningOut = true, errorMessage = null, feedbackMessage = null)
            authRepository.logout()
            cloudSyncRepository.refreshStatus()
            _uiState.value = _uiState.value.copy(
                isSigningOut = false,
                feedbackMessage = "Signed out. Switched to local profile."
            )
        }
    }

    fun clearMessages() {
        _uiState.value = _uiState.value.copy(feedbackMessage = null, errorMessage = null)
    }
}
