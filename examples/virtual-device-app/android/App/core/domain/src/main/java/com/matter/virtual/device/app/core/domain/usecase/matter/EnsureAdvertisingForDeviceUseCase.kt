package com.matter.virtual.device.app.core.domain.usecase.matter

import com.matter.virtual.device.app.core.data.repository.MatterRepository
import javax.inject.Inject

class EnsureAdvertisingForDeviceUseCase @Inject constructor(private val matterRepository: MatterRepository) {

  operator fun invoke(deviceTypeId: Int, discriminator: Int) {
    matterRepository.ensureAdvertisingFor(deviceTypeId, discriminator)
  }
}
