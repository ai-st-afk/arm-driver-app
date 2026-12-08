package ru.profstroyservices.armdriver.ui.settings

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import okhttp3.Credentials
import retrofit2.HttpException
import ru.profstroyservices.armdriver.data.network.GatewayApi
import ru.profstroyservices.armdriver.data.network.SupportAssignmentDto
import ru.profstroyservices.armdriver.data.network.SupportInstallationsDto
import ru.profstroyservices.armdriver.data.network.SupportSnapshotDto
import javax.inject.Inject

data class SupportUiState(
    val authorized: Boolean = false,
    val busy: Boolean = false,
    val matches: List<SupportAssignmentDto>? = null,
    val snapshot: SupportSnapshotDto? = null,
    val installations: SupportInstallationsDto? = null,
    val error: String? = null
)

@HiltViewModel
class SupportViewModel @Inject constructor(private val api: GatewayApi) : ViewModel() {
    private val _state = MutableStateFlow(SupportUiState())
    val state = _state.asStateFlow()
    private var authorization: String? = null
    private var request: Job? = null

    fun openInstallations(password: String) {
        val auth = authorization ?: password.takeIf(String::isNotEmpty)?.let {
            Credentials.basic("support", it, Charsets.UTF_8)
        } ?: return
        sendRequest {
            val result = api.getSupportInstallations(auth)
            authorization = auth
            _state.value.copy(authorized = true, installations = result)
        }
    }

    fun closeInstallations() {
        request?.cancel()
        _state.value = _state.value.copy(installations = null, busy = false, error = null)
    }

    fun search(query: String, password: String) {
        val auth = authorization ?: password.takeIf(String::isNotEmpty)?.let {
            Credentials.basic("support", it, Charsets.UTF_8)
        } ?: return
        sendRequest {
            val result = api.findSupportAssignments(auth, query.trim())
            authorization = auth
            SupportUiState(authorized = true, matches = result.assignments)
        }
    }

    fun open(assignment: SupportAssignmentDto) {
        val auth = authorization ?: return
        sendRequest {
            val detail = api.getSupportAssignment(auth, assignment.id)
            _state.value.copy(snapshot = detail)
        }
    }

    fun closeSnapshot() {
        request?.cancel()
        _state.value = _state.value.copy(snapshot = null, busy = false, error = null)
    }

    fun lock() {
        request?.cancel()
        authorization = null
        _state.value = SupportUiState()
    }

    private fun sendRequest(fetch: suspend () -> SupportUiState) {
        if (_state.value.busy) return
        _state.value = _state.value.copy(busy = true, error = null)
        request = viewModelScope.launch {
            try {
                _state.value = fetch().copy(busy = false)
            } catch (error: CancellationException) {
                throw error
            } catch (error: HttpException) {
                _state.value = when (error.code()) {
                    401 -> {
                        authorization = null
                        SupportUiState(error = "Неверный пароль")
                    }
                    404 -> {
                        authorization = null
                        SupportUiState(error = "Данные недоступны на этом шлюзе")
                    }
                    429 -> _state.value.copy(busy = false, error = "Слишком много попыток входа. Попробуйте позже.")
                    else -> _state.value.copy(busy = false, error = "Шлюз не смог загрузить служебные данные")
                }
            } catch (error: Exception) {
                _state.value = _state.value.copy(busy = false, error = "Не удалось связаться со шлюзом")
            }
        }
    }
}
