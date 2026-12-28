package io.wildos.link

import android.accessibilityservice.AccessibilityService
import android.app.KeyguardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Rect
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityWindowInfo
import io.wildos.link.proto.Payload
import kotlinx.serialization.json.put
import java.io.ByteArrayOutputStream
import java.util.concurrent.Executors

/**
 * The small picture of the home screen in the PC's Phone widget. Android
 * lets an app take one unasked only as an accessibility service. It is of
 * the home screen alone: never an app, the recent apps, an open
 * notification or the lock screen.
 */
class HomePicture : AccessibilityService() {
    private val glance = Runnable { look() }
    private val worker = Executors.newSingleThreadExecutor()
    private var taken = 0L

    override fun onServiceConnected() {
        service = this
        Link.recheck()
    }

    override fun onUnbind(intent: Intent?): Boolean {
        service = null
        latest = null
        Link.main.removeCallbacks(glance)
        Link.recheck()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        worker.shutdown()
        super.onDestroy()
    }

    override fun onInterrupt() {}

    // Only says that something moved: what is on screen is looked at once it is still.
    override fun onAccessibilityEvent(event: AccessibilityEvent) = lookSoon()

    private fun lookSoon() {
        Link.main.removeCallbacks(glance)
        Link.main.postDelayed(glance, 1200)
    }

    private fun look() {
        val now = SystemClock.elapsedRealtime()
        if (taken != 0L && now - taken < EVERY || Link.takers(FEATURE).isEmpty() || !atHome()) return
        taken = now
        takeScreenshot(Display.DEFAULT_DISPLAY, worker, object : TakeScreenshotCallback {
            override fun onSuccess(result: ScreenshotResult) {
                val picture = result.hardwareBuffer.use { buffer ->
                    val whole = Bitmap.wrapHardwareBuffer(buffer, result.colorSpace)?.copy(Bitmap.Config.ARGB_8888, false) ?: return
                    Bitmap.createScaledBitmap(whole, WIDTH, WIDTH * whole.height / whole.width, true)
                }
                // Something may have opened while it was being taken.
                Link.main.post {
                    if (!atHome()) {
                        taken = 0
                        return@post
                    }
                    Thread {
                        val bytes = ByteArrayOutputStream().also { picture.compress(Bitmap.CompressFormat.JPEG, 82, it) }.toByteArray()
                        latest = Picture(bytes, picture.width, picture.height)
                        Link.takers(FEATURE).forEach(::send)
                    }.start()
                }
            }

            override fun onFailure(code: Int) {
                taken = 0
            }
        })
    }

    /** True only when sure, so a launcher that cannot be told apart gives no picture. */
    private fun atHome(): Boolean {
        if (!getSystemService(PowerManager::class.java).isInteractive || getSystemService(KeyguardManager::class.java).isKeyguardLocked) return false
        val home = packageManager.resolveActivity(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME), PackageManager.MATCH_DEFAULT_ONLY)
            ?.activityInfo?.packageName ?: return false
        val root = rootInActiveWindow ?: return false
        if (root.packageName != home) return false
        fun shows(id: String) = root.findAccessibilityNodeInfosByViewId("$home:id/$id").any { it.isVisibleToUser }
        if (!shows("workspace") || HIDING.any(::shows)) return false
        // The bars are system windows too, but thin ones. A notification that
        // pops up, or any app's window over the home screen, is not.
        val height = resources.displayMetrics.heightPixels
        return windows.none { window ->
            val at = Rect().also(window::getBoundsInScreen)
            window.id != root.windowId && (window.type != AccessibilityWindowInfo.TYPE_SYSTEM || at.height() > height / 10)
        }
    }

    private class Picture(val bytes: ByteArray, val width: Int, val height: Int)

    companion object {
        const val FEATURE = "screen"
        private const val WIDTH = 270
        private const val EVERY = 60_000L
        private val HIDING = listOf("overview_panel", "snapshot", "apps_view")

        @Volatile private var service: HomePicture? = null
        @Volatile private var latest: Picture? = null

        fun component(context: Context) = ComponentName(context, HomePicture::class.java)

        fun allowed(context: Context) = Settings.Secure.getString(context.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
            .orEmpty().split(':').any { ComponentName.unflattenFromString(it) == component(context) }

        /** The PC asks when it comes back. */
        fun asked(pc: String) {
            if (latest != null) send(pc) else Link.engine?.send(pc, "wildos.screen") { put("unavailable", true) }
            Link.main.post { service?.lookSoon() }
        }

        private fun send(pc: String) {
            val picture = latest ?: return
            Link.engine?.sendWithPayload(pc, "wildos.screen", Payload(picture.bytes.size.toLong(), { picture.bytes.inputStream() })) {
                put("width", picture.width)
                put("height", picture.height)
            }
        }
    }
}
