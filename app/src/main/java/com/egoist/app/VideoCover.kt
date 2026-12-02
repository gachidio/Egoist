package com.egoist.app

import kotlin.math.max

internal data class VideoScale(val x: Float, val y: Float)

internal fun videoCover(
    width: Int,
    height: Int,
    videoWidth: Int,
    videoHeight: Int,
    pixelWidthHeightRatio: Float,
): VideoScale? {
    if (width <= 0 || height <= 0 || videoWidth <= 0 || videoHeight <= 0) return null
    if (!pixelWidthHeightRatio.isFinite() || pixelWidthHeightRatio <= 0f) return null
    val displayAspect = width.toFloat() / height
    val videoAspect = videoWidth * pixelWidthHeightRatio / videoHeight
    return VideoScale(max(1f, videoAspect / displayAspect), max(1f, displayAspect / videoAspect))
}
