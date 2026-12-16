package com.matter.virtual.device.app.feature.qrcode

import androidx.lifecycle.*
import com.matter.virtual.device.app.core.common.Event
import com.matter.virtual.device.app.core.common.MatterSettings
import com.matter.virtual.device.app.core.common.successOr
import com.matter.virtual.device.app.core.domain.usecase.matter.GetManualPairingCodeStringUseCase
import com.matter.virtual.device.app.core.domain.usecase.matter.EnsureAdvertisingForDeviceUseCase
import com.matter.virtual.device.app.core.domain.usecase.matter.GetQrcodeStringUseCase
import com.matter.virtual.device.app.core.domain.usecase.matter.IsCommissioningSessionEstablishmentStarted
import com.matter.virtual.device.app.core.domain.usecase.matter.ObserveCommissioningWindowOpenUseCase
import com.matter.virtual.device.app.core.domain.usecase.matter.OpenCommissioningWindowUseCase
import com.matter.virtual.device.app.core.domain.usecase.matter.StartMatterAppServiceUseCase
import com.matter.virtual.device.app.core.model.Payload
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.Json
import timber.log.Timber

@OptIn(ExperimentalSerializationApi::class)
@HiltViewModel
class QrcodeViewModel
@Inject
constructor(
  private val getQrcodeStringUseCase: GetQrcodeStringUseCase,
  private val getManualPairingCodeStringUseCase: GetManualPairingCodeStringUseCase,
  private val isCommissioningSessionEstablishmentStarted:
    IsCommissioningSessionEstablishmentStarted,
  private val startMatterAppServiceUseCase: StartMatterAppServiceUseCase,
  private val ensureAdvertisingForDeviceUseCase: EnsureAdvertisingForDeviceUseCase,
  private val openCommissioningWindowUseCase: OpenCommissioningWindowUseCase,
  private val observeCommissioningWindowOpenUseCase: ObserveCommissioningWindowOpenUseCase,
  savedStateHandle: SavedStateHandle
) : ViewModel() {

  private var discriminator: Int = 0

  private val _windowOpen = MutableLiveData<Boolean>(false)

  /** True while the commissioning window is open; the QR page shows a "reopen" panel when false. */
  val windowOpen: LiveData<Boolean>
    get() = _windowOpen

  private val _uiState = MutableLiveData<Event<QrcodeUiState>>(Event(QrcodeUiState.Loading))
  val uiState: LiveData<Event<QrcodeUiState>>
    get() = _uiState

  init {
    viewModelScope.launch {
      val jsonSettings = savedStateHandle.get<String>("setting")
      jsonSettings?.let {
        val matterSettings = Json.decodeFromString<MatterSettings>(it)
        discriminator = matterSettings.discriminator

        startMatterAppServiceUseCase(matterSettings)
        // Always hand the commissionable advertisement over to the device type being started,
        // even when the Matter service was already running for another device type.
        ensureAdvertisingForDeviceUseCase(
          matterSettings.device.deviceTypeId.toInt(),
          matterSettings.discriminator,
        )
        delay(500)

        val payload =
          Payload(
            onboardingType = matterSettings.onboardingType,
            discriminator = matterSettings.discriminator
          )

        val qrCode = getQrcodeStringUseCase(payload).successOr("")
        val manualPairingCode = getManualPairingCodeStringUseCase(payload).successOr("")

        _uiState.value = Event(QrcodeUiState.Qrcode(qrCode, manualPairingCode))

        val isCommissioningSessionEstablishmentStarted =
          isCommissioningSessionEstablishmentStarted().successOr(false)
        if (isCommissioningSessionEstablishmentStarted) {
          Timber.d("Session Establishment Started")
          _uiState.value = Event(QrcodeUiState.SessionEstablishmentStarted)
        }
      }
    }
  }

  init {
    viewModelScope.launch {
      observeCommissioningWindowOpenUseCase().collect { open -> _windowOpen.value = open }
    }
  }

  fun reopenCommissioningWindow(onResult: (Boolean) -> Unit) {
    viewModelScope.launch {
      val opened = openCommissioningWindowUseCase(discriminator).successOr(false)
      onResult(opened)
    }
  }

  override fun onCleared() {
    super.onCleared()
    Timber.d("onCleared()")
  }
}

sealed interface QrcodeUiState {
  object Loading : QrcodeUiState

  data class Qrcode(val qrCode: String, val manualPairingCode: String) : QrcodeUiState

  object SessionEstablishmentStarted : QrcodeUiState
}
