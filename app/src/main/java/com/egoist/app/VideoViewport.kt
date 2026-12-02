package com.egoist.app

import android.content.Context
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.drawable.ColorDrawable
import android.view.TextureView
import android.widget.FrameLayout
import androidx.media3.common.VideoSize

internal class VideoViewport(context: Context) : FrameLayout(context) {
    val texture = TextureView(context)
    private val shutter = ColorDrawable(Color.BLACK)
    private val transform = Matrix()
    private var videoSize = VideoSize.UNKNOWN

    init {
        addView(texture, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        texture.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> updateTransform() }
        foreground = shutter
    }

    fun setVideoSize(size: VideoSize) {
        videoSize = size
        updateTransform()
    }

    fun showVideo() {
        foreground = null
    }

    fun resetVideo() {
        foreground = shutter
        setVideoSize(VideoSize.UNKNOWN)
    }

    private fun updateTransform() {
        val width = texture.width
        val height = texture.height
        // Media3 already reports oriented dimensions. Scale the texture content
        // about the center while keeping the texture itself at viewport size.
        val cover = videoCover(width, height, videoSize.width, videoSize.height, videoSize.pixelWidthHeightRatio)
        transform.reset()
        if (cover != null) transform.setScale(cover.x, cover.y, width / 2f, height / 2f)
        texture.setTransform(transform)
    }
}
