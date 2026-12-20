package ai.nuxie.nux

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import androidx.activity.ComponentActivity
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Lightweight, lifecycle-safe `ActivityResultRegistry` bridge enabling
 * `NuxDefaultAppAdapter` to launch Android runtime permission dialogs and
 * system Settings intents from any hosting [ComponentActivity] with zero host
 * boilerplate.
 */
internal object NuxActivityResultBridge {
    private val keySequence = AtomicLong(1L)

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
    ): Map<String, Boolean> {
        if (permissions.isEmpty() || activity.isFinishing || activity.isDestroyed) {
            return emptyMap()
        }
        val key = "nux_perm_${keySequence.getAndIncrement()}"
        val deferred = CompletableDeferred<Map<String, Boolean>>()
        var launcher: ActivityResultLauncher<Array<String>>? = null
        return try {
            withContext(Dispatchers.Main.immediate) {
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
            runCatching {
                if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) {
                    launcher?.unregister()
                } else {
                    withContext(Dispatchers.Main.immediate) {
                        launcher?.unregister()
                    }
                }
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
        return try {
            withContext(Dispatchers.Main.immediate) {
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
            runCatching {
                if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) {
                    launcher?.unregister()
                } else {
                    withContext(Dispatchers.Main.immediate) {
                        launcher?.unregister()
                    }
                }
            }
        }
    }
}
