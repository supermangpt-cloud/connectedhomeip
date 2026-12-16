package com.matter.virtual.device.app.core.domain.usecase.matter

import com.matter.virtual.device.app.core.data.repository.MatterRepository
import javax.inject.Inject
import kotlinx.coroutines.flow.StateFlow

class ObserveCommissioningWindowOpenUseCase
@Inject
constructor(private val matterRepository: MatterRepository) {

  operator fun invoke(): StateFlow<Boolean> {
    return matterRepository.commissioningWindowOpen
  }
}
