package com.digitalbalance.app.ui.screens.auth

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.digitalbalance.app.domain.repository.AuthRepository
import com.digitalbalance.app.domain.repository.AuthResult
import com.digitalbalance.app.domain.repository.CloudSyncRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import javax.inject.Inject

data class AuthUiState(
    val isLoading: Boolean = false,
    val errorMessage: String? = null,
    val isSuccess: Boolean = false
)

@HiltViewModel
class AuthViewModel @Inject constructor(
    private val authRepository: AuthRepository,
    private val cloudSyncRepository: CloudSyncRepository
) : ViewModel() {

    private val _uiState = MutableStateFlow(AuthUiState())
    val uiState: StateFlow<AuthUiState> = _uiState.asStateFlow()

    fun login(email: String, pass: String) {
        if (_uiState.value.isLoading) return

        viewModelScope.launch {
            _uiState.value = AuthUiState(isLoading = true)
            when (val result = authRepository.login(email, pass)) {
                is AuthResult.Success -> {
                    _uiState.value = AuthUiState(isSuccess = true)
                    launch {
                        cloudSyncRepository.restoreCloudSettingsIfNewer()
                        cloudSyncRepository.syncAllUserData(manualTrigger = false)
                    }
                }
                is AuthResult.Error -> {
                    _uiState.value = AuthUiState(errorMessage = result.message)
                }
            }
        }
    }

    fun signUp(email: String, pass: String, displayName: String) {
        if (_uiState.value.isLoading) return

        viewModelScope.launch {
            _uiState.value = AuthUiState(isLoading = true)
            when (val result = authRepository.signUp(email, pass, displayName)) {
                is AuthResult.Success -> {
                    _uiState.value = AuthUiState(isSuccess = true)
                    launch {
                        cloudSyncRepository.syncAllUserData(manualTrigger = false)
                    }
                }
                is AuthResult.Error -> {
                    _uiState.value = AuthUiState(errorMessage = result.message)
                }
            }
        }
    }

    fun clearError() {
        _uiState.value = _uiState.value.copy(errorMessage = null)
    }
}
