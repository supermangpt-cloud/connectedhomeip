package com.matter.virtual.device.app.core.matter

import android.content.Context
import chip.appserver.ChipAppServer
import chip.appserver.ChipAppServerDelegate
import chip.platform.*
import com.matter.virtual.device.app.Clusters
import com.matter.virtual.device.app.DeviceApp
import com.matter.virtual.device.app.DeviceAppCallback
import com.matter.virtual.device.app.DeviceEventType
import com.matter.virtual.device.app.core.common.MatterConstants
import com.matter.virtual.device.app.core.common.MatterSettings
import com.matter.virtual.device.app.core.matter.manager.DoorLockManagerStub
import com.matter.virtual.device.app.core.matter.manager.OnOffManagerStub
import com.matter.virtual.device.app.core.matter.manager.PowerSourceManagerStub
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import timber.log.Timber

@Singleton
class MatterApp
@Inject
constructor(
  @ApplicationContext private val context: Context,
  private val deviceApp: DeviceApp,
  private val onOffManagerStub: OnOffManagerStub,
  private val doorLockManagerStub: DoorLockManagerStub,
  private val powerSourceManagerStub: PowerSourceManagerStub
) {

  private var androidChipPlatform: AndroidChipPlatform? = null
  private var wifiManagerImpl: WifiManagerImpl? = null
  private var chipAppServer: ChipAppServer? = null
  private val deviceEventCallbackList = ArrayList<MatterDeviceEventCallback>()

  /** Device type whose commissionable advertisement is currently on air (null when none). */
  private var advertisedDeviceTypeId: Int? = null

  private var deviceTypeIdOfCurrentRun: Int? = null

  fun start(matterSettings: MatterSettings) {
    Timber.d("start():$matterSettings")
    deviceTypeIdOfCurrentRun = matterSettings.device.deviceTypeId.toInt()

    deviceApp.setCallback(
      object : DeviceAppCallback {
        override fun onClusterInit(app: DeviceApp, clusterId: Long, endpoint: Int) {
          Timber.d("onClusterInit():clusterId:$clusterId,endpoint:$endpoint")
          when (clusterId) {
            Clusters.ClusterId_OnOff -> {
              app.setOnOffManager(endpoint, onOffManagerStub)
              onOffManagerStub.initAttributeValue()
            }
            Clusters.ClusterId_DoorLock -> {
              app.setDoorLockManager(endpoint, doorLockManagerStub)
              doorLockManagerStub.initAttributeValue()
            }
            Clusters.ClusterId_PowerSource -> {
              app.setPowerSourceManager(endpoint, powerSourceManagerStub)
              powerSourceManagerStub.initAttributeValue()
            }
          }
        }

        override fun onEvent(event: Long) {
          Timber.d("onEvent():event:$event")

          when (event) {
            DeviceEventType.EventId_DnssdInitialized -> {
              Timber.d("DNS-SD Platform Initialized")
            }
            DeviceEventType.EventId_CHIPoBLEConnectionEstablished -> {
              Timber.d("BLE Connection Established")
            }
            DeviceEventType.EventId_CommissioningComplete -> {
              Timber.d("Commissioning Complete")
              deviceEventCallbackList.forEach { callback -> callback.onCommissioningCompleted() }
            }
            DeviceEventType.EventId_FabricRemoved -> {
              Timber.d("Fabric Removed")
              deviceEventCallbackList.forEach { callback -> callback.onFabricRemoved() }
            }
          }
        }
      }
    )

    androidChipPlatform =
      AndroidChipPlatform(
        AndroidBleManager(),
        AndroidNfcCommissioningManager(),
        PreferencesKeyValueStoreManager(context),
        MatterPreferencesConfigurationManager(
          context,
          matterSettings.device.deviceTypeId,
          context.resources.getString(matterSettings.device.deviceNameResId),
          matterSettings.discriminator
        ),
        NsdManagerServiceResolver(context),
        NsdManagerServiceBrowser(context),
        ChipMdnsCallbackImpl(),
        DiagnosticDataProviderImpl(context)
      )

    // The NetworkCommissioning WiFi driver joins networks on the app's behalf; the Java
    // implementation is only reachable after the CHIP stack (and its JNI) is up.
    val wifiManager = WifiManagerImpl(context)
    // A Matter device must keep receiving mDNS multicast; hold the lock for the whole app lifetime
    // instead of relying on the framework's transient mdns-daemon lock.
    wifiManager.acquireMulticastLock()
    wifiManagerImpl = wifiManager
    androidChipPlatform?.setWifiManager(wifiManager)
    // Device role needs a BLE peripheral so a controller can discover and commission us.
    androidChipPlatform?.setBlePeripheral(ChipBlePeripheral(context))

    androidChipPlatform?.updateCommissionableDataProviderData(
      MatterConstants.TEST_SPAKE2P_VERIFIER,
      MatterConstants.TEST_SPAKE2P_SALT,
      MatterConstants.TEST_SPAKE2P_ITERATION_COUNT,
      MatterConstants.TEST_SETUP_PASSCODE,
      matterSettings.discriminator
    )

    deviceApp.preServerInit()

    chipAppServer = ChipAppServer()
    chipAppServer?.startAppWithDelegate(
      object : ChipAppServerDelegate {
        override fun onCommissioningSessionEstablishmentStarted() {
          Timber.d("onCommissioningSessionEstablishmentStarted()")
          deviceEventCallbackList.forEach { callback ->
            callback.onCommissioningSessionEstablishmentStarted()
          }
        }

        override fun onCommissioningSessionStarted() {
          Timber.d("onCommissioningSessionStarted()")
        }

        override fun onCommissioningSessionEstablishmentError(errorCode: Int) {
          Timber.d("onCommissioningSessionEstablishmentError():$errorCode")
          deviceEventCallbackList.forEach { callback ->
            callback.onCommissioningSessionEstablishmentError(errorCode)
          }
        }

        override fun onCommissioningSessionStopped() {
          Timber.d("onCommissioningSessionStopped()")
        }

        override fun onCommissioningWindowOpened() {
          Timber.d("onCommissioningWindowOpened()")
          deviceEventCallbackList.forEach { callback -> callback.onCommissioningWindowOpened() }
        }

        override fun onCommissioningWindowClosed() {
          Timber.d("onCommissioningWindowClosed()")
          deviceEventCallbackList.forEach { callback -> callback.onCommissioningWindowClosed() }
        }
      }
    )

    deviceApp.postServerInit(matterSettings.device.deviceTypeId.toInt())

    // Server::Init disables BLE advertising when a fabric already exists, so the QR page of a
    // re-started or re-paired device would show a window that nobody can reach. Open one explicitly.
    ensureAdvertisingFor(matterSettings.device.deviceTypeId.toInt(), matterSettings.discriminator)
  }

  fun stop() {
    closeCommissioningWindow()
    chipAppServer?.stopApp()
  }

  /** Reopens the commissioning window (15 min) so the device can be paired again without a reset. */
  fun openCommissioningWindow(discriminator: Int): Boolean {
    val opened = deviceApp.openCommissioningWindow(discriminator, SETUP_PASSCODE, null)
    Timber.d("openCommissioningWindow():$opened")
    if (opened) {
      advertisedDeviceTypeId = deviceTypeIdOfCurrentRun
      deviceEventCallbackList.forEach { callback -> callback.onCommissioningWindowOpened() }
    }
    return opened
  }


  /**
   * Makes sure the commissionable advertisement belongs to [deviceTypeId]: anything advertising a
   * different device type (or a stale window) is stopped first, then a window opens with
   * [discriminator]. Called on every QR page entry, including when the Matter service is already
   * running, because in that case MatterApp.start() is not called again.
   */
  fun ensureAdvertisingFor(deviceTypeId: Int, discriminator: Int) {
    if (advertisedDeviceTypeId == deviceTypeId && deviceApp.isCommissioningWindowOpen()) {
      Timber.d("ensureAdvertisingFor(): already advertising deviceType=$deviceTypeId")
      return
    }

    deviceApp.closeCommissioningWindow()
    advertisedDeviceTypeId = null

    // The provider only exposes the discriminator through updateCommissionableDataProviderData();
    // SetSetupDiscriminator() is not implemented on Android. Refresh it first so the basic
    // commissioning window advertises this device type's discriminator.
    androidChipPlatform?.updateCommissionableDataProviderData(
      MatterConstants.TEST_SPAKE2P_VERIFIER,
      MatterConstants.TEST_SPAKE2P_SALT,
      MatterConstants.TEST_SPAKE2P_ITERATION_COUNT,
      MatterConstants.TEST_SETUP_PASSCODE,
      discriminator
    )

    val opened = deviceApp.openCommissioningWindow(discriminator, SETUP_PASSCODE, null)
    Timber.d("ensureAdvertisingFor(): deviceType=$deviceTypeId disc=$discriminator opened=$opened")
    if (opened) {
      advertisedDeviceTypeId = deviceTypeId
      deviceEventCallbackList.forEach { callback -> callback.onCommissioningWindowOpened() }
    }
  }

  fun closeCommissioningWindow() {
    deviceApp.closeCommissioningWindow()
    advertisedDeviceTypeId = null
  }

  /** True while the device advertises for commissioning. */
  fun isCommissioningWindowOpen(): Boolean {
    return deviceApp.isCommissioningWindowOpen()
  }

  fun reset() {
    chipAppServer?.resetApp()
  }

  fun addDeviceEventCallback(deviceEventCallback: MatterDeviceEventCallback) {
    Timber.d("Hit")
    if (!this.deviceEventCallbackList.contains(deviceEventCallback)) {
      Timber.d("Add")
      this.deviceEventCallbackList.add(deviceEventCallback)
    }
  }

  fun removeDeviceEventCallback(deviceEventCallback: MatterDeviceEventCallback) {
    Timber.d("Hit")
    if (this.deviceEventCallbackList.contains(deviceEventCallback)) {
      Timber.d("Remove")
      this.deviceEventCallbackList.remove(deviceEventCallback)
    }
  }

  private companion object {
    // Matches the passcode in the Setup page QR payload (20202021).
    const val SETUP_PASSCODE = 20202021L
  }
}
