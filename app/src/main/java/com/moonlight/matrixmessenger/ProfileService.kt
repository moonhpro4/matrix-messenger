package com.moonlight.matrixmessenger

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.net.Uri
import android.util.Base64
import android.util.LruCache
import android.widget.ImageView
import androidx.exifinterface.media.ExifInterface
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.concurrent.ConcurrentHashMap

/**
 * Display name and profile picture, stored under "profile:<subdomain>:<username>"
 * as {"name": "...", "avatar": "<small base64 JPEG>", "updatedAt": ...}.
 * The picture is shrunk to 256 px (~15 KB) so it costs almost nothing to store.
 */
class ProfileService(private val kv: KvStore) {

    data class Profile(val name: String, val avatar: Bitmap?, val avatarB64: String?)

    private fun key(identity: String): String =
        "profile:" + (Identity.parse(identity)?.keyPrefix() ?: identity.trim().lowercase())

    fun get(identity: String): Profile? {
        val json = kv.get(key(identity)) ?: return null
        return try {
            val o = JSONObject(json)
            val b64 = o.optString("avatar", "").ifBlank { null }
            Profile(o.optString("name", ""), b64?.let { decode(it) }, b64)
        } catch (e: Exception) {
            null
        }
    }

    fun save(identity: String, name: String, avatar: Bitmap?) {
        val o = JSONObject()
            .put("name", name.trim())
            .put("updatedAt", System.currentTimeMillis())
        if (avatar != null) o.put("avatar", encode(avatar))
        kv.put(key(identity), o.toString())
        Avatars.forget(identity)
    }

    companion object {
        const val AVATAR_PX = 256

        fun encode(bmp: Bitmap): String {
            val out = ByteArrayOutputStream()
            bmp.compress(Bitmap.CompressFormat.JPEG, 82, out)
            return Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
        }

        fun decode(b64: String): Bitmap? = try {
            val bytes = Base64.decode(b64, Base64.NO_WRAP)
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
        } catch (e: Exception) {
            null
        }

        /** Loads a picked photo, fixes its rotation and crops it to a square avatar. */
        fun loadAvatarFromUri(context: Context, uri: Uri): Bitmap? {
            val resolver = context.contentResolver
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
            if (bounds.outWidth <= 0) return null
            var sample = 1
            while (minOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= AVATAR_PX) sample *= 2
            val raw = resolver.openInputStream(uri)?.use {
                BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = sample })
            } ?: return null

            val rotation = try {
                resolver.openInputStream(uri)?.use {
                    when (ExifInterface(it).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)) {
                        ExifInterface.ORIENTATION_ROTATE_90 -> 90f
                        ExifInterface.ORIENTATION_ROTATE_180 -> 180f
                        ExifInterface.ORIENTATION_ROTATE_270 -> 270f
                        else -> 0f
                    }
                } ?: 0f
            } catch (e: Exception) { 0f }

            val side = minOf(raw.width, raw.height)
            val m = Matrix()
            val scale = AVATAR_PX.toFloat() / side
            m.postScale(scale, scale)
            if (rotation != 0f) m.postRotate(rotation)
            return Bitmap.createBitmap(raw, (raw.width - side) / 2, (raw.height - side) / 2, side, side, m, true)
        }
    }
}

/** Shows profile pictures and names everywhere, cached so lists scroll smoothly. */
object Avatars {
    private val kv = CloudflareKvClient()
    private val service = ProfileService(kv)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val bitmaps = LruCache<String, Bitmap>(80)
    private val names = ConcurrentHashMap<String, String>()
    private val checked = ConcurrentHashMap<String, Long>()

    fun forget(identity: String) {
        bitmaps.remove(identity)
        names.remove(identity)
        checked.remove(identity)
    }

    /** The person's chosen name if they set one, else their username. */
    fun displayName(identity: String): String =
        names[identity]?.ifBlank { null } ?: Identity.parse(identity)?.username ?: identity

    /** Puts [identity]'s picture into [view] (grey person icon until it loads). */
    fun load(view: ImageView, identity: String, onLoaded: (() -> Unit)? = null) {
        view.tag = identity
        val cached = bitmaps.get(identity)
        if (cached != null) {
            view.setImageBitmap(cached)
        } else {
            view.setImageResource(R.drawable.avatar_placeholder)
        }
        val last = checked[identity] ?: 0L
        if (System.currentTimeMillis() - last < 5 * 60 * 1000) return
        checked[identity] = System.currentTimeMillis()
        scope.launch {
            val profile = try { withContext(Dispatchers.IO) { service.get(identity) } } catch (e: Exception) { null }
            if (profile != null) {
                names[identity] = profile.name
                profile.avatar?.let { bitmaps.put(identity, it) }
            }
            if (view.tag == identity) {
                bitmaps.get(identity)?.let { view.setImageBitmap(it) }
            }
            onLoaded?.invoke()
        }
    }

    /**
     * Loads the name (and picture) in the background, then calls [onReady].
     * Does nothing if it was fetched in the last few minutes.
     */
    fun prefetch(identity: String, onReady: () -> Unit) {
        val last = checked[identity] ?: 0L
        if (System.currentTimeMillis() - last < 5 * 60 * 1000) return
        checked[identity] = System.currentTimeMillis()
        scope.launch {
            val profile = try { withContext(Dispatchers.IO) { service.get(identity) } } catch (e: Exception) { null }
            if (profile != null) {
                names[identity] = profile.name
                profile.avatar?.let { bitmaps.put(identity, it) }
                checked[identity] = System.currentTimeMillis()
            }
            onReady()
        }
    }
}
