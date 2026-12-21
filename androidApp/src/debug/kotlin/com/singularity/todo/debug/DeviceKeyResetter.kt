package com.singularity.todo.debug

import com.singularity.todo.core.backup.DeviceKeyStore
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject

/**
 * Forgets the device key the archives are sealed under.
 *
 * The key is asked for **once per device**: the person types the password
 * once, it wraps the key, and from then on the device seals its archives on its
 * own. That is the design, and it is why a flow that drives the password dialog
 * can only drive it on a device that has never been authorised — on the same
 * device a second time the button is gone and the flow waits for a dialog that
 * cannot open.
 *
 * The key lives in the platform keystore, not in the database, so
 * `reset=content` does not reach it: the rows of the profile are gone and the
 * device is still authorised. This is the counterpart of that reset — the same
 * role for the secret that `reset=content` plays for the rows.
 *
 * The archives this device already wrote cannot be opened afterwards: the key
 * was their only copy. On a device a test fixture owns, that is the price of
 * asking for the password again.
 *
 * It stands in its own file because forgetting a secret is not the activity's
 * business: the activity answers deep links, and this answers one of them.
 */
object DeviceKeyResetter : KoinComponent {
    /** Forgets the device key and the block the password wraps. */
    suspend fun forget() {
        // The type argument is spelled out. A bare `by inject()` leaves the
        // consumer invisible to the orphan-binding audit, which would then read
        // the binding as unwired — and an audit that cannot see the one caller
        // of a binding is an audit that will ask for the binding to be removed.
        val deviceKeyStore by inject<DeviceKeyStore>()
        deviceKeyStore.clear()
        android.util.Log.i("DebugSeedActivity", "reset(backupKey) forgot the device key")
    }
}
