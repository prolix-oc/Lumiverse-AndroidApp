package chat.lumiverse.prototype

import android.media.AudioAttributes
import android.media.MediaDataSource
import android.media.MediaPlayer
import android.util.Base64
import android.webkit.WebView
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import org.json.JSONObject

/** One-shot completion sounds from the selected main frame, without a media session. */
class NativeNotificationSound(private val view: WebView) {
    private var selected: String? = null
    private var player: MediaPlayer? = null
    private var pending: ((Boolean) -> Unit)? = null

    fun select(url: String?) {
        stop()
        selected = NativeNotifications.origin(url)
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)) return
        WebViewCompat.removeWebMessageListener(view, CHANNEL)
        val origin = selected ?: return
        WebViewCompat.addWebMessageListener(view, CHANNEL, setOf(origin)) { _, message, source, mainFrame, proxy ->
            if (!mainFrame || selected != origin || NativeNotifications.origin(source.toString()) != origin ||
                NativeNotifications.origin(view.url) != origin) return@addWebMessageListener
            val raw = message.data ?: return@addWebMessageListener
            if (raw.length > MAX_ENCODED + 128) return@addWebMessageListener
            val request = try { JSONObject(raw) } catch (_: Exception) { return@addWebMessageListener }
            val id = request.optString("id")
            if (id.isEmpty() || id.length > 32) return@addWebMessageListener
            val reply: (Boolean) -> Unit = { played ->
                proxy.postMessage(JSONObject().put("id", id).put("played", played).toString())
            }
            when (request.optString("action")) {
                "play" -> play(request.optString("data"), origin, reply)
                "stop" -> { stop(); reply(true) }
            }
        }
    }

    private fun play(encoded: String, origin: String, reply: (Boolean) -> Unit) {
        stop()
        val bytes = if (encoded.length in 1..MAX_ENCODED) {
            try { Base64.decode(encoded, Base64.NO_WRAP) } catch (_: IllegalArgumentException) { null }
        } else null
        if (bytes == null || bytes.size !in 1..MAX_BYTES) { reply(false); return }

        pending = reply
        try {
            val next = MediaPlayer()
            player = next
            next.setAudioAttributes(AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                .build())
            next.setDataSource(object : MediaDataSource() {
                override fun getSize() = bytes.size.toLong()
                override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
                    if (position >= bytes.size) return -1
                    val start = position.toInt()
                    val count = minOf(size, bytes.size - start)
                    bytes.copyInto(buffer, offset, start, start + count)
                    return count
                }
                override fun close() {}
            })
            next.setOnPreparedListener {
                if (player !== next) return@setOnPreparedListener
                if (selected != origin || NativeNotifications.origin(view.url) != origin) {
                    stop()
                    return@setOnPreparedListener
                }
                try {
                    next.setVolume(0.5f, 0.5f)
                    next.start()
                } catch (_: RuntimeException) {
                    finish(false)
                    return@setOnPreparedListener
                }
                val started = pending
                pending = null
                started?.invoke(true)
            }
            next.setOnErrorListener { _, _, _ ->
                if (player === next) finish(false)
                true
            }
            next.setOnCompletionListener { if (player === next) stop() }
            next.prepareAsync()
        } catch (_: Exception) { finish(false) }
    }

    fun stop() = finish(true)

    private fun finish(handled: Boolean) {
        val previous = player
        val reply = pending
        player = null
        pending = null
        previous?.release()
        reply?.invoke(handled)
    }

    companion object {
        private const val CHANNEL = "lumiverseNotificationSound"
        private const val MAX_BYTES = 2 * 1024 * 1024
        private const val MAX_ENCODED = (MAX_BYTES + 2) / 3 * 4
    }
}
