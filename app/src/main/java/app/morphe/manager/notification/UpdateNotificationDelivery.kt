/*
 * Copyright 2026 Morphe.
 * https://github.com/MorpheApp/morphe-manager
 */

package app.morphe.manager.notification

import android.app.Application
import app.morphe.manager.domain.manager.PreferencesManager
import app.morphe.manager.license.DeviceLicenseManager
import app.morphe.manager.worker.UpdateCheckWorker

/** SyMorphe checks the signed channel with WorkManager on every device, including GMS devices. */
class UpdateNotificationDelivery(
    private val app: Application,
    private val prefs: PreferencesManager
) {
    val hasGms: Boolean get() = false

    suspend fun sync(runNow: Boolean = false) {
        if (DeviceLicenseManager.isLicensed(app) &&
            (prefs.backgroundUpdateNotifications.get() || prefs.automaticEcosystemUpdates.get())
        ) {
            UpdateCheckWorker.schedule(app, prefs.updateCheckInterval.get())
            if (runNow) UpdateCheckWorker.runNow(app)
        } else {
            UpdateCheckWorker.cancel(app)
        }
    }
}
