package ai.nuxie.nux

import android.Manifest
import android.app.Activity
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.provider.ContactsContract
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import java.lang.ref.WeakReference
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** Terminal status returned by `nux/system` `share(...)`. */
enum class NuxShareStatus(val wireValue: String) {
    SHARED("shared"),
    CANCELED("canceled"),
    UNAVAILABLE("unavailable"),
}

/** Result returned by `nux/system` `share(text, url, title)`. */
data class NuxShareResult @JvmOverloads constructor(
    val status: NuxShareStatus,
    val activity: String? = null,
) {
    internal fun orderedPrimerFields(): List<NuxValue> = listOf(
        NuxValue.StringValue(status.wireValue),
        activity?.let(NuxValue::StringValue) ?: NuxValue.Null,
    )
}

/** Requested media filter for `nux/system` `pickMedia(kind, limit)`. */
enum class NuxMediaPickKind(val wireValue: String) {
    IMAGES("images"),
    VIDEOS("videos"),
    ANY("any"),
    ;

    companion object {
        fun fromWire(raw: String?): NuxMediaPickKind? =
            entries.firstOrNull { it.wireValue == raw }
    }
}

/** Kind of an individual picked media item. */
enum class NuxPickedMediaKind(val wireValue: String) {
    IMAGE("image"),
    VIDEO("video"),
}

/** One media item returned by `nux/system` `pickMedia(kind, limit)`. */
data class NuxPickedMediaItem(
    val uri: String,
    val kind: NuxPickedMediaKind,
    val width: Double,
    val height: Double,
) {
    internal fun toNuxValue(): NuxValue = NuxValue.Record(
        linkedMapOf(
            "uri" to NuxValue.StringValue(uri),
            "kind" to NuxValue.StringValue(kind.wireValue),
            "width" to NuxValue.Number(width),
            "height" to NuxValue.Number(height),
        ),
    )
}

/** Terminal status returned by `nux/system` `pickMedia(...)`. */
enum class NuxMediaPickStatus(val wireValue: String) {
    SELECTED("selected"),
    CANCELED("canceled"),
    UNAVAILABLE("unavailable"),
}

/** Result returned by `nux/system` `pickMedia(kind, limit)`. */
data class NuxMediaPickResult @JvmOverloads constructor(
    val status: NuxMediaPickStatus,
    val items: List<NuxPickedMediaItem> = emptyList(),
) {
    internal fun orderedPrimerFields(): List<NuxValue> = listOf(
        NuxValue.StringValue(status.wireValue),
        NuxValue.ListValue(items.map(NuxPickedMediaItem::toNuxValue)),
    )
}

/** Terminal status returned by `nux/system` `pickContact()`. */
enum class NuxContactPickStatus(val wireValue: String) {
    SELECTED("selected"),
    CANCELED("canceled"),
    UNAVAILABLE("unavailable"),
}

/** Result returned by `nux/system` `pickContact()`. */
data class NuxContactPickResult @JvmOverloads constructor(
    val status: NuxContactPickStatus,
    val displayName: String? = null,
    val email: String? = null,
    val phone: String? = null,
) {
    internal fun orderedPrimerFields(): List<NuxValue> = listOf(
        NuxValue.StringValue(status.wireValue),
        displayName?.let(NuxValue::StringValue) ?: NuxValue.Null,
        email?.let(NuxValue::StringValue) ?: NuxValue.Null,
        phone?.let(NuxValue::StringValue) ?: NuxValue.Null,
    )
}

/** Host adapter servicing `nux/system` client externs (`share`, `pickMedia`, `pickContact`). */
interface NuxSystemAdapter {
    suspend fun share(text: String?, url: String?, title: String?): NuxShareResult

    suspend fun pickMedia(kind: NuxMediaPickKind, limit: Int): NuxMediaPickResult

    suspend fun pickContact(): NuxContactPickResult
}

/**
 * Default Android system sheet adapter backed by `Intent.createChooser` (Share),
 * AndroidX `PickVisualMedia` / `PickMultipleVisualMedia` (out-of-process Photo
 * Picker requiring zero storage permissions), and `ActivityResultContracts.PickContact`.
 */
class NuxDefaultSystemAdapter internal constructor(
    private val contextProvider: () -> Context?,
    private val hasExplicitContext: Boolean,
) : NuxSystemAdapter {
    @JvmOverloads
    constructor(context: Context? = null) : this(
        contextProvider = weakContextProvider(context),
        hasExplicitContext = context != null,
    )

    internal fun withContextProvider(provider: () -> Context?): NuxDefaultSystemAdapter {
        if (hasExplicitContext) return this
        return NuxDefaultSystemAdapter(
            contextProvider = provider,
            hasExplicitContext = false,
        )
    }

    override suspend fun share(text: String?, url: String?, title: String?): NuxShareResult {
        val parts = buildList {
            text?.takeIf { it.isNotBlank() }?.let(::add)
            url?.takeIf { it.isNotBlank() }?.let(::add)
        }
        val body = if (parts.isNotEmpty()) {
            parts.joinToString("\n")
        } else {
            title?.takeIf { it.isNotBlank() }.orEmpty()
        }
        if (body.isEmpty()) {
            return NuxShareResult(NuxShareStatus.UNAVAILABLE)
        }
        val ctx = contextProvider()
        val componentActivity = NuxActivityResultBridge.findComponentActivity(ctx)
        val plainActivity = componentActivity ?: NuxActivityResultBridge.findActivity(ctx)
            ?: return NuxShareResult(NuxShareStatus.UNAVAILABLE)
        val sendIntent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, body)
            title?.takeIf { it.isNotBlank() }?.let { putExtra(Intent.EXTRA_SUBJECT, it) }
        }
        val receiverContext = plainActivity.applicationContext ?: plainActivity
        val requestId = shareSequence.getAndIncrement()
        val action = "ai.nuxie.nux.SHARE_TARGET_CHOSEN_$requestId"
        val chosenDeferred = CompletableDeferred<String?>()
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                val component: ComponentName? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent?.getParcelableExtra(Intent.EXTRA_CHOSEN_COMPONENT, ComponentName::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent?.getParcelableExtra(Intent.EXTRA_CHOSEN_COMPONENT)
                }
                chosenDeferred.complete(component?.flattenToShortString())
            }
        }
        ContextCompat.registerReceiver(
            receiverContext,
            receiver,
            IntentFilter(action),
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        return try {
            val callbackIntent = Intent(action).setPackage(receiverContext.packageName)
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0
            val pendingIntent = PendingIntent.getBroadcast(receiverContext, requestId, callbackIntent, flags)
            val chooser = Intent.createChooser(sendIntent, title, pendingIntent.intentSender)
            val returned = if (componentActivity != null) {
                NuxActivityResultBridge.launchForReturn(componentActivity, chooser)
            } else {
                NuxActivityResultBridge.launchActivityAndAwaitResume(plainActivity, chooser)
            }
            val chosen = if (chosenDeferred.isCompleted) {
                chosenDeferred.await()
            } else if (returned) {
                withTimeoutOrNull(150L) { chosenDeferred.await() }
            } else {
                null
            }
            if (chosen != null) {
                NuxShareResult(NuxShareStatus.SHARED, chosen)
            } else {
                NuxShareResult(NuxShareStatus.CANCELED, null)
            }
        } finally {
            runCatching { receiverContext.unregisterReceiver(receiver) }
        }
    }

    override suspend fun pickMedia(kind: NuxMediaPickKind, limit: Int): NuxMediaPickResult {
        val ctx = contextProvider()
        val activity = NuxActivityResultBridge.findComponentActivity(ctx)
            ?: return NuxMediaPickResult(NuxMediaPickStatus.UNAVAILABLE)
        val mediaType = when (kind) {
            NuxMediaPickKind.IMAGES -> ActivityResultContracts.PickVisualMedia.ImageOnly
            NuxMediaPickKind.VIDEOS -> ActivityResultContracts.PickVisualMedia.VideoOnly
            NuxMediaPickKind.ANY -> ActivityResultContracts.PickVisualMedia.ImageAndVideo
        }
        val request = PickVisualMediaRequest(mediaType)
        val uris = try {
            NuxActivityResultBridge.pickVisualMedia(activity, request, limit.coerceAtLeast(1))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Throwable) {
            return NuxMediaPickResult(NuxMediaPickStatus.UNAVAILABLE)
        }
        if (uris.isEmpty()) {
            return NuxMediaPickResult(NuxMediaPickStatus.CANCELED)
        }
        val resolveContext = ctx ?: activity
        val items = withContext(Dispatchers.IO) {
            uris.map { uri -> inspectMediaUri(resolveContext, uri, kind) }
        }
        return NuxMediaPickResult(NuxMediaPickStatus.SELECTED, items)
    }

    override suspend fun pickContact(): NuxContactPickResult {
        val ctx = contextProvider()
        val activity = NuxActivityResultBridge.findComponentActivity(ctx)
            ?: return NuxContactPickResult(NuxContactPickStatus.UNAVAILABLE)
        val contactUri = try {
            NuxActivityResultBridge.pickContact(activity)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Throwable) {
            return NuxContactPickResult(NuxContactPickStatus.UNAVAILABLE)
        } ?: return NuxContactPickResult(NuxContactPickStatus.CANCELED)
        val resolveContext = ctx ?: activity
        return withContext(Dispatchers.IO) {
            readContact(resolveContext, contactUri)
        }
    }

    private fun inspectMediaUri(
        context: Context,
        uri: Uri,
        requestedKind: NuxMediaPickKind,
    ): NuxPickedMediaItem {
        val mime = runCatching { context.contentResolver.getType(uri) }.getOrNull().orEmpty()
        val isVideo = mime.startsWith("video/") || requestedKind == NuxMediaPickKind.VIDEOS
        val pickedKind = if (isVideo) NuxPickedMediaKind.VIDEO else NuxPickedMediaKind.IMAGE
        var width = 0.0
        var height = 0.0
        if (!isVideo) {
            runCatching {
                context.contentResolver.openInputStream(uri)?.use { stream ->
                    val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    BitmapFactory.decodeStream(stream, null, opts)
                    if (opts.outWidth > 0 && opts.outHeight > 0) {
                        width = opts.outWidth.toDouble()
                        height = opts.outHeight.toDouble()
                    }
                }
            }
        }
        return NuxPickedMediaItem(
            uri = uri.toString(),
            kind = pickedKind,
            width = width,
            height = height,
        )
    }

    private fun readContact(context: Context, contactUri: Uri): NuxContactPickResult {
        var displayName: String? = null
        var contactId: String? = null
        runCatching {
            context.contentResolver.query(
                contactUri,
                arrayOf(ContactsContract.Contacts._ID, ContactsContract.Contacts.DISPLAY_NAME),
                null,
                null,
                null,
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val idIdx = cursor.getColumnIndex(ContactsContract.Contacts._ID)
                    val nameIdx = cursor.getColumnIndex(ContactsContract.Contacts.DISPLAY_NAME)
                    if (idIdx >= 0) contactId = cursor.getString(idIdx)
                    if (nameIdx >= 0) displayName = cursor.getString(nameIdx)
                }
            }
        }
        var email: String? = null
        var phone: String? = null
        // Query the contact's Entity sub-URI first because PickContact grants temporary
        // URI permission on `contactUri` (and its subpaths) without requiring READ_CONTACTS.
        runCatching {
            val entityUri = Uri.withAppendedPath(contactUri, ContactsContract.Contacts.Entity.CONTENT_DIRECTORY)
            context.contentResolver.query(
                entityUri,
                arrayOf(
                    ContactsContract.Contacts.Entity.MIMETYPE,
                    ContactsContract.Contacts.Entity.DATA1,
                ),
                null,
                null,
                null,
            )?.use { cursor ->
                val mimeIdx = cursor.getColumnIndex(ContactsContract.Contacts.Entity.MIMETYPE)
                val dataIdx = cursor.getColumnIndex(ContactsContract.Contacts.Entity.DATA1)
                while (cursor.moveToNext()) {
                    if (mimeIdx < 0 || dataIdx < 0) break
                    val mime = cursor.getString(mimeIdx)
                    val value = cursor.getString(dataIdx)
                    if (email == null && mime == ContactsContract.CommonDataKinds.Email.CONTENT_ITEM_TYPE) {
                        email = value
                    } else if (phone == null && mime == ContactsContract.CommonDataKinds.Phone.CONTENT_ITEM_TYPE) {
                        phone = value
                    }
                    if (email != null && phone != null) break
                }
            }
        }
        val id = contactId
        val hasReadContacts = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.READ_CONTACTS,
        ) == PackageManager.PERMISSION_GRANTED
        if (!id.isNullOrEmpty() && hasReadContacts) {
            if (email == null) {
                runCatching {
                    context.contentResolver.query(
                        ContactsContract.CommonDataKinds.Email.CONTENT_URI,
                        arrayOf(ContactsContract.CommonDataKinds.Email.ADDRESS),
                        "${ContactsContract.CommonDataKinds.Email.CONTACT_ID} = ?",
                        arrayOf(id),
                        null,
                    )?.use { cursor ->
                        if (cursor.moveToFirst()) {
                            email = cursor.getString(0)
                        }
                    }
                }
            }
            if (phone == null) {
                runCatching {
                    context.contentResolver.query(
                        ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                        arrayOf(ContactsContract.CommonDataKinds.Phone.NUMBER),
                        "${ContactsContract.CommonDataKinds.Phone.CONTACT_ID} = ?",
                        arrayOf(id),
                        null,
                    )?.use { cursor ->
                        if (cursor.moveToFirst()) {
                            phone = cursor.getString(0)
                        }
                    }
                }
            }
        }
        return NuxContactPickResult(
            status = NuxContactPickStatus.SELECTED,
            displayName = displayName,
            email = email,
            phone = phone,
        )
    }

    private companion object {
        val shareSequence = AtomicInteger(1)

        fun weakContextProvider(context: Context?): () -> Context? {
            val ref = context?.let(::WeakReference)
            val app = context?.applicationContext
            return { ref?.get() ?: app }
        }
    }
}
