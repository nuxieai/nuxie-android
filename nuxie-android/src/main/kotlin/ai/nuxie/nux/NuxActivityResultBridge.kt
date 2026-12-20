package ai.nuxie.nux

import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import androidx.activity.ComponentActivity
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext

/**
 * Lightweight, lifecycle-safe Activity result bridge enabling
 * `NuxDefaultAppAdapter` and `NuxPlayBillingAdapter` to launch Android runtime
 * permission dialogs and system Settings/Store intents with zero host boilerplate.
 *
 * - Serializes concurrent runtime permission requests via [permissionMutex]
 *   and retains ownership until the OS dialog actually finishes or the host
 *   Activity is destroyed (even if the awaiting coroutine is cancelled).
 * - Observes `Lifecycle.Event.ON_DESTROY` so activity teardown/recreation
 *   settles pending requests instead of suspending indefinitely.
 * - Provides an `ActivityLifecycleCallbacks` return-await fallback for plain
 *   `android.app.Activity` hosts launching Settings intents.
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
    ): Map<String, Boolean> {
        if (permissions.isEmpty() || activity.isFinishing || activity.isDestroyed) {
            return emptyMap()
        }
        permissionMutex.lock()
        val mutexReleased = AtomicBoolean(false)
        fun releaseMutexOnce() {
            if (mutexReleased.compareAndSet(false, true)) {
                permissionMutex.unlock()
            }
        }

        val key = "nux_perm_${keySequence.getAndIncrement()}"
        val deferred = CompletableDeferred<Map<String, Boolean>>()
        val cleaned = AtomicBoolean(false)
        var launcher: ActivityResultLauncher<Array<String>>? = null
        var destroyObserver: LifecycleEventObserver? = null

        fun settleAndRelease(result: Map<String, Boolean>) {
            if (cleaned.compareAndSet(false, true)) {
                runCatching { destroyObserver?.let { activity.lifecycle.removeObserver(it) } }
                runCatching { launcher?.unregister() }
                deferred.complete(result)
                releaseMutexOnce()
            }
        }

        destroyObserver = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_DESTROY) {
                settleAndRelease(emptyMap())
            }
        }

        try {
            withContext(Dispatchers.Main.immediate) {
                if (activity.isFinishing || activity.isDestroyed ||
                    activity.lifecycle.currentState == Lifecycle.State.DESTROYED
                ) {
                    settleAndRelease(emptyMap())
                    return@withContext
                }
                activity.lifecycle.addObserver(destroyObserver)
                launcher = activity.activityResultRegistry.register(
                    key,
                    ActivityResultContracts.RequestMultiplePermissions(),
                ) { grants ->
                    settleAndRelease(grants)
                }
                launcher?.launch(permissions)
            }
            return deferred.await()
        } catch (cancelled: CancellationException) {
            // Keep the launcher + mutex alive until the visible OS permission dialog
            // completes or the Activity is destroyed so Android never rejects a
            // subsequent prompt with an empty result.
            throw cancelled
        } catch (_: Throwable) {
            withContext(NonCancellable + Dispatchers.Main.immediate) {
                settleAndRelease(emptyMap())
            }
            return emptyMap()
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

    suspend fun launchActivityAndAwaitResume(
        activity: Activity,
        intent: Intent,
    ): Boolean {
        if (activity.isFinishing || activity.isDestroyed) {
            return false
        }
        val application = activity.application ?: return false
        val deferred = CompletableDeferred<Boolean>()
        val sawPause = AtomicBoolean(false)
        val callbacks = object : Application.ActivityLifecycleCallbacks {
            override fun onActivityCreated(a: Activity, savedInstanceState: Bundle?) {}
            override fun onActivityStarted(a: Activity) {}
            override fun onActivityResumed(a: Activity) {
                if (a === activity && sawPause.get()) {
                    deferred.complete(true)
                }
            }
            override fun onActivityPaused(a: Activity) {
                if (a === activity) {
                    sawPause.set(true)
                }
            }
            override fun onActivityStopped(a: Activity) {}
            override fun onActivitySaveInstanceState(a: Activity, outState: Bundle) {}
            override fun onActivityDestroyed(a: Activity) {
                if (a === activity) {
                    deferred.complete(false)
                }
            }
        }
        return try {
            withContext(Dispatchers.Main.immediate) {
                application.registerActivityLifecycleCallbacks(callbacks)
                activity.startActivity(intent)
            }
            deferred.await()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Throwable) {
            false
        } finally {
            withContext(NonCancellable + Dispatchers.Main.immediate) {
                runCatching { application.unregisterActivityLifecycleCallbacks(callbacks) }
            }
        }
    }

    suspend fun pickVisualMedia(
        activity: ComponentActivity,
        request: PickVisualMediaRequest,
        limit: Int,
    ): List<Uri> {
        if (activity.isFinishing || activity.isDestroyed) {
            throw IllegalStateException("Host activity is not active")
        }
        val key = "nux_media_${keySequence.getAndIncrement()}"
        val deferred = CompletableDeferred<List<Uri>>()
        var singleLauncher: ActivityResultLauncher<PickVisualMediaRequest>? = null
        var multiLauncher: ActivityResultLauncher<PickVisualMediaRequest>? = null
        val destroyObserver = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_DESTROY) {
                deferred.complete(emptyList())
            }
        }
        val effectiveLimit = limit.coerceAtLeast(1)
        val platformMax = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            runCatching { MediaStore.getPickImagesMaxLimit() }.getOrDefault(100).coerceAtLeast(2)
        } else {
            100
        }
        val launcherMax = minOf(effectiveLimit, platformMax)
        return try {
            withContext(Dispatchers.Main.immediate) {
                if (activity.isFinishing || activity.isDestroyed ||
                    activity.lifecycle.currentState == Lifecycle.State.DESTROYED
                ) {
                    throw IllegalStateException("Host activity is destroyed")
                }
                activity.lifecycle.addObserver(destroyObserver)
                if (effectiveLimit <= 1) {
                    singleLauncher = activity.activityResultRegistry.register(
                        key,
                        ActivityResultContracts.PickVisualMedia(),
                    ) { uri ->
                        deferred.complete(if (uri != null) listOf(uri) else emptyList())
                    }
                    singleLauncher?.launch(request)
                } else {
                    multiLauncher = activity.activityResultRegistry.register(
                        key,
                        ActivityResultContracts.PickMultipleVisualMedia(launcherMax),
                    ) { uris ->
                        deferred.complete(uris.take(effectiveLimit))
                    }
                    multiLauncher?.launch(request)
                }
            }
            deferred.await()
        } finally {
            withContext(NonCancellable + Dispatchers.Main.immediate) {
                runCatching { activity.lifecycle.removeObserver(destroyObserver) }
                runCatching { singleLauncher?.unregister() }
                runCatching { multiLauncher?.unregister() }
            }
        }
    }

    suspend fun pickContact(activity: ComponentActivity): Uri? {
        if (activity.isFinishing || activity.isDestroyed) {
            throw IllegalStateException("Host activity is not active")
        }
        val key = "nux_contact_${keySequence.getAndIncrement()}"
        val deferred = CompletableDeferred<Uri?>()
        var launcher: ActivityResultLauncher<Void?>? = null
        val destroyObserver = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_DESTROY) {
                deferred.complete(null)
            }
        }
        return try {
            withContext(Dispatchers.Main.immediate) {
                if (activity.isFinishing || activity.isDestroyed ||
                    activity.lifecycle.currentState == Lifecycle.State.DESTROYED
                ) {
                    throw IllegalStateException("Host activity is destroyed")
                }
                activity.lifecycle.addObserver(destroyObserver)
                launcher = activity.activityResultRegistry.register(
                    key,
                    ActivityResultContracts.PickContact(),
                ) { uri ->
                    deferred.complete(uri)
                }
                launcher?.launch(null)
            }
            deferred.await()
        } finally {
            withContext(NonCancellable + Dispatchers.Main.immediate) {
                runCatching { activity.lifecycle.removeObserver(destroyObserver) }
                runCatching { launcher?.unregister() }
            }
        }
    }
}
