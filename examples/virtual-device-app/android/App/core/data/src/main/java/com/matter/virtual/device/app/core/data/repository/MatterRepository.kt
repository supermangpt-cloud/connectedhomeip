package com.matter.virtual.device.app.core.data.repository

import com.matter.virtual.device.app.core.common.MatterSettings
import com.matter.virtual.device.app.core.model.Payload
import kotlinx.coroutines.flow.StateFlow

interface MatterRepository {
  fun getQrcodeString(payload: Payload): String

  fun getManualPairingCodeString(payload: Payload): String

  suspend fun startMatterAppService(matterSettings: MatterSettings)

  suspend fun stopMatterAppService()

  /** Stops the Matter service and shuts the process down: used by factory reset. */
  suspend fun resetMatterAppService()

  fun reset()

  /** Reopens the commissioning window so an already commissioned device can be paired again. */
  fun saveDiscriminator(discriminator: Int)

  fun getDiscriminator(): Int

  fun ensureAdvertisingFor(deviceTypeId: Int, discriminator: Int)

  fun refreshCommissioningWindowState()

  fun openCommissioningWindow(discriminator: Int): Boolean

  fun closeCommissioningWindow()

  /** True while the commissioning window is open (i.e. while BLE advertising is running). */
  val commissioningWindowOpen: StateFlow<Boolean>

  suspend fun isCommissioningCompleted(): Boolean

  suspend fun isCommissioningSessionEstablishmentStarted(): Boolean

  suspend fun isFabricRemoved(): Boolean
}
