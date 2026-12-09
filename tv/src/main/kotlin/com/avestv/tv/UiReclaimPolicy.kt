package com.avestv.tv

internal object UiReclaimPolicy {
    fun shouldScheduleAutoReclaim(
        isFinishing: Boolean,
        isChangingConfigurations: Boolean,
        awaitingExternalDialog: Boolean,
    ): Boolean = !isFinishing && !isChangingConfigurations && !awaitingExternalDialog
}
