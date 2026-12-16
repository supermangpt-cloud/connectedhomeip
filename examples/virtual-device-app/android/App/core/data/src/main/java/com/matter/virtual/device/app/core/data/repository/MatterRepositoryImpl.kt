package com.matter.virtual.device.app.core.data.repository

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.os.Build
import com.matter.virtual.device.app.core.common.MatterSettings
import com.matter.virtual.device.app.core.matter.*
import com.matter.virtual.device.app.core.model.Payload
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.resume
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import timber.log.Timber

@Singleton
internal class MatterRepositoryImpl
@Inject
constructor(
  @ApplicationContext private val context: Context,
  private val matterApi: MatterApi,
  private val matterApp: MatterApp
) : MatterRepository {

  private companion object {
    const val KEY_DISCRIMINATOR = "discriminator"
  }

  private val _commissioningWindowOpen = MutableStateFlow(false)
  override val commissioningWindowOpen: StateFlow<Boolean> = _commissioningWindowOpen.asStateFlow()

  private val windowEventCallback =
    object : MatterDeviceEventCallback {
      override fun onCommissioningWindowOpened() {
        _commissioningWindowOpen.value = true
      }

      override fun onCommissioningWindowClosed() {
        _commissioningWindowOpen.value = false
      }
    }

  init {
    matterApp.addDeviceEventCallback(windowEventCallback)
  }

  private val settingsPrefs by lazy {
    context.getSharedPreferences("virtual_device_matter_settings", Context.MODE_PRIVATE)
  }

  override fun saveDiscriminator(discriminator: Int) {
    settingsPrefs.edit().putInt(KEY_DISCRIMINATOR, discriminator).apply()
  }

  override fun getDiscriminator(): Int {
    return settingsPrefs.getInt(KEY_DISCRIMINATOR, 0)
  }

  override fun getQrcodeString(payload: Payload): String {
    return matterApi.getQrcodeString(payload)
  }

  override fun getManualPairingCodeString(payload: Payload): String {
    return matterApi.getManualPairingCodeString(payload)
  }

  @OptIn(ExperimentalSerializationApi::class)
  override suspend fun startMatterAppService(matterSettings: MatterSettings) {
    Timber.d("startMatterAppService():$matterSettings")
    saveDiscriminator(matterSettings.discriminator)

    if (!isMatterAppServiceRunning()) {
      val intent =
        Intent(context, MatterAppService::class.java).apply {
          this.action = MatterAppServiceConstants.ACTION_START_MATTER_APP_SERVICE
          val jsonSettings = Json.encodeToString(matterSettings)
          this.putExtra("setting", jsonSettings)
        }

      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
        context.startForegroundService(intent)
      } else {
        context.startService(intent)
      }
    } else {
      // The service keeps running between device types, so MatterApp.start() is not called again:
      // move the commissionable advertisement over to the device type being started now.
      matterApp.ensureAdvertisingFor(
        matterSettings.device.deviceTypeId.toInt(),
        matterSettings.discriminator,
      )
    }
  }

  override suspend fun stopMatterAppService() {
    Timber.d("stopMatterAppService()")

    if (isMatterAppServiceRunning()) {
      val intent =
        Intent(context, MatterAppService::class.java).apply {
          this.action = MatterAppServiceConstants.ACTION_STOP_MATTER_APP_SERVICE
        }

      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
        context.startForegroundService(intent)
      } else {
        context.startService(intent)
      }
    }
  }

  override fun ensureAdvertisingFor(deviceTypeId: Int, discriminator: Int) {
    matterApp.ensureAdvertisingFor(deviceTypeId, discriminator)
  }

  override fun refreshCommissioningWindowState() {
    _commissioningWindowOpen.value = matterApp.isCommissioningWindowOpen()
  }

  override fun openCommissioningWindow(discriminator: Int): Boolean {
    val opened = matterApp.openCommissioningWindow(discriminator)
    _commissioningWindowOpen.value = opened
    return opened
  }

  override fun closeCommissioningWindow() {
    matterApp.closeCommissioningWindow()
  }

  override suspend fun resetMatterAppService() {
    Timber.d("resetMatterAppService()")
    val intent =
      Intent(context, MatterAppService::class.java).apply {
        this.action = MatterAppServiceConstants.ACTION_RESET_MATTER_APP_SERVICE
      }
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
      context.startForegroundService(intent)
    } else {
      context.startService(intent)
    }
  }

  override fun reset() {
    Timber.d("reset()")
    matterApp.reset()
  }

  override suspend fun isCommissioningCompleted() =
    withTimeout(300000) {
      suspendCancellableCoroutine { cancellableContinuation ->
        Timber.d("isCommissioningCompleted()")
        val deviceEventCallback =
          object : MatterDeviceEventCallback {
            override fun onCommissioningCompleted() {
              Timber.d("onCommissioningCompleted()")
              if (cancellableContinuation.isActive) {
                cancellableContinuation.resume(true)
              }
            }
          }

        matterApp.addDeviceEventCallback(deviceEventCallback)

        cancellableContinuation.invokeOnCancellation {
          matterApp.removeDeviceEventCallback(deviceEventCallback)
        }
      }
    }

  override suspend fun isCommissioningSessionEstablishmentStarted() =
    suspendCancellableCoroutine { cancellableContinuation ->
      Timber.d("isCommissioningSessionEstablishmentStarted()")
      val deviceEventCallback =
        object : MatterDeviceEventCallback {
          override fun onCommissioningSessionEstablishmentStarted() {
            Timber.d("onCommissioningSessionEstablishmentStarted()")
            if (cancellableContinuation.isActive) {
              cancellableContinuation.resume(true)
            }
          }
        }

      matterApp.addDeviceEventCallback(deviceEventCallback)

      cancellableContinuation.invokeOnCancellation {
        matterApp.removeDeviceEventCallback(deviceEventCallback)
      }
    }

  override suspend fun isFabricRemoved() = suspendCancellableCoroutine { cancellableContinuation ->
    Timber.d("isFabricRemoved()")
    val deviceEventCallback =
      object : MatterDeviceEventCallback {
        override fun onFabricRemoved() {
          Timber.d("onFabricRemoved()")
          if (cancellableContinuation.isActive) {
            cancellableContinuation.resume(true)
          }
        }
      }

    matterApp.addDeviceEventCallback(deviceEventCallback)

    cancellableContinuation.invokeOnCancellation {
      matterApp.removeDeviceEventCallback(deviceEventCallback)
    }
  }

  private fun isMatterAppServiceRunning(): Boolean {
    val activityManager = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager?
    activityManager?.let {
      it.getRunningServices(Integer.MAX_VALUE).forEach { serviceInfo ->
        Timber.d("${serviceInfo.service.className}:${MatterAppService::class.java.name}")
        if (serviceInfo.service.className == MatterAppService::class.java.name) {
          Timber.d("true")
          return true
        }
      }
    }

    Timber.d("false")
    return false
  }
}
