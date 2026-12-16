package com.dimbacast.dimbacast.stream

import android.graphics.SurfaceTexture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * Pure-Android replacement for the Flutter texture registry the encoder used for its two previews
 * (live camera preview and the decoded "encoded" preview).
 *
 * Each entry owns a *detached* [SurfaceTexture] (API 26+). The camera/decoder renders into it through
 * a Surface; the UI shows it by handing the same SurfaceTexture to a TextureView (see PreviewTextureView).
 */
class TextureRegistry {

    interface SurfaceTextureEntry {
        fun id(): Long
        fun surfaceTexture(): SurfaceTexture?
        fun release()
    }

    fun createSurfaceTexture(): SurfaceTextureEntry {
        val st = SurfaceTexture(false)
        val id = ids.incrementAndGet()
        textures[id] = st
        return object : SurfaceTextureEntry {
            @Volatile private var released = false
            override fun id() = id
            override fun surfaceTexture(): SurfaceTexture? = if (released) null else st
            override fun release() {
                if (released) return
                released = true
                textures.remove(id)
                try { st.release() } catch (_: Exception) {}
            }
        }
    }

    companion object {
        private val ids = AtomicLong(0)
        private val textures = ConcurrentHashMap<Long, SurfaceTexture>()

        /** Lookup used by the UI to attach a preview to a texture id returned from the encoder. */
        fun lookup(id: Long): SurfaceTexture? = textures[id]
    }
}
