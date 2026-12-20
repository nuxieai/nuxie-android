package ai.nuxie.nux

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import androidx.activity.ComponentActivity
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Lightweight, lifecycle-safe `ActivityResultRegistry` bridge enabling
 * `NuxDefaultAppAdapter` and `NuxPlayBillingAdapter` to launch Android runtime
 * permission dialogs and system Settings/Store intents from any hosting
 * [ComponentActivity] with zero host boilerplate.
 *
 * - Serializes concurrent runtime permission requests via [permissionMutex]
 *   (Android permits only one active permission prompt at a time).
 * - Observes `Lifecycle.Event.ON_DESTROY` so activity teardown/recreation
 *   settles any pending [CompletableDeferred] instead of suspending forever.
 * - Unregisters launchers and lifecycle observers inside [NonCancellable] so
 *   coroutine cancellation never leaks Activity callbacks.
 */
internal object NuxActivityResultBridge {
    private val keySequence = AtomicLong(1L)
    private val permissionMutex = Mutex()

    fun findActivity(context: Context?): Activity? {
        var current = context
        while (current != null) {
            if (current is Activity) return current
            current = (current as? ContextWrapper)?.baseContext
        }
        return null
    }

    fun findComponentActivity(context: Context?): ComponentActivity? =
        findActivity(context) as? ComponentActivity

    suspend fun requestPermissions(
        activity: ComponentActivity,
        permissions: Array<String>,
    ): Map<String, Boolean> = permissionMutex.withLock {
        if (permissions.isEmpty() || activity.isFinishing || activity.isDestroyed) {
            return@withLock emptyMap()
        }
        val key = "nux_perm_${keySequence.getAndIncrement()}"
        val deferred = CompletableDeferred<Map<String, Boolean>>()
        var launcher: ActivityResultLauncher<Array<String>>? = null
        val destroyObserver = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_DESTROY) {
                deferred.complete(emptyMap())
            }
        }
        return@withLock try {
            withContext(Dispatchers.Main.immediate) {
                if (activity.isFinishing || activity.isDestroyed ||
                    activity.lifecycle.currentState == Lifecycle.State.DESTROYED
                ) {
                    deferred.complete(emptyMap())
                    return@withContext
                }
                activity.lifecycle.addObserver(destroyObserver)
                launcher = activity.activityResultRegistry.register(
                    key,
                    ActivityResultContracts.RequestMultiplePermissions(),
                ) { grants ->
                    deferred.complete(grants)
                }
                launcher?.launch(permissions)
            }
            deferred.await()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Throwable) {
            emptyMap()
        } finally {
            withContext(NonCancellable + Dispatchers.Main.immediate) {
                runCatching { activity.lifecycle.removeObserver(destroyObserver) }
                runCatching { launcher?.unregister() }
            }
        }
    }

    suspend fun launchForReturn(
        activity: ComponentActivity,
        intent: Intent,
    ): Boolean {
        if (activity.isFinishing || activity.isDestroyed) {
            return false
        }
        val key = "nux_intent_${keySequence.getAndIncrement()}"
        val deferred = CompletableDeferred<Boolean>()
        var launcher: ActivityResultLauncher<Intent>? = null
        val destroyObserver = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_DESTROY) {
                deferred.complete(false)
            }
        }
        return try {
            withContext(Dispatchers.Main.immediate) {
                if (activity.isFinishing || activity.isDestroyed ||
                    activity.lifecycle.currentState == Lifecycle.State.DESTROYED
                ) {
                    deferred.complete(false)
                    return@withContext
                }
                activity.lifecycle.addObserver(destroyObserver)
                launcher = activity.activityResultRegistry.register(
                    key,
                    ActivityResultContracts.StartActivityForResult(),
                ) {
                    deferred.complete(true)
                }
                launcher?.launch(intent)
            }
            deferred.await()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Throwable) {
            false
        } finally {
            withContext(NonCancellable + Dispatchers.Main.immediate) {
                runCatching { activity.lifecycle.removeObserver(destroyObserver) }
                runCatching { launcher?.unregister() }
            }
        }
    }
}
