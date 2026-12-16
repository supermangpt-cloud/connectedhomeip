package com.matter.virtual.device.app.core.domain.usecase.matter

import com.matter.virtual.device.app.core.data.repository.MatterRepository
import javax.inject.Inject

class GetDiscriminatorUseCase @Inject constructor(private val matterRepository: MatterRepository) {

  operator fun invoke(): Int {
    return matterRepository.getDiscriminator()
  }
}
