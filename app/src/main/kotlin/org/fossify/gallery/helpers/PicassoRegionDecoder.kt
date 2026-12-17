package org.fossify.gallery.helpers

import android.content.Context
import android.graphics.*
import android.net.Uri
import com.davemorrissey.labs.subscaleview.ImageRegionDecoder

class PicassoRegionDecoder(
    val showHighestQuality: Boolean,
    val screenWidth: Int,
    val screenHeight: Int,
    val minTileDpi: Int,
    /**
     * Mirrored EXIF orientations (2, 4, 5, 7) are shown as a horizontal flip followed by a rotation.
     * The view only handles the rotation, so the flip has to happen here.
     */
    val flipHorizontally: Boolean = false
) : ImageRegionDecoder {
    private var decoder: BitmapRegionDecoder? = null
    private val decoderLock = Any()

    override fun init(context: Context, uri: Uri): Point {
        val newUri = Uri.parse(uri.toString().replace("%", "%25").replace("#", "%23"))
        val inputStream = context.contentResolver.openInputStream(newUri)
        decoder = BitmapRegionDecoder.newInstance(inputStream!!, false)
        return Point(decoder!!.width, decoder!!.height)
    }

    override fun decodeRegion(rect: Rect, sampleSize: Int): Bitmap {
        synchronized(decoderLock) {
            var newSampleSize = sampleSize
            if (!showHighestQuality && minTileDpi == LOW_TILE_DPI) {
                if ((rect.width() > rect.height() && screenWidth > screenHeight) || (rect.height() > rect.width() && screenHeight > screenWidth)) {
                    if ((rect.width() / sampleSize > screenWidth || rect.height() / sampleSize > screenHeight)) {
                        newSampleSize *= 2
                    }
                }
            }

            val options = BitmapFactory.Options()
            options.inSampleSize = newSampleSize
            options.inPreferredConfig = Bitmap.Config.ARGB_8888
            val sourceRect = if (flipHorizontally) {
                val width = decoder!!.width
                Rect(width - rect.right, rect.top, width - rect.left, rect.bottom)
            } else {
                rect
            }

            val bitmap = decoder!!.decodeRegion(sourceRect, options)
                ?: throw RuntimeException("Region decoder returned null bitmap - image format may not be supported")

            return if (flipHorizontally) {
                val matrix = Matrix().apply { setScale(-1f, 1f) }
                Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, false).also {
                    if (it !== bitmap) {
                        bitmap.recycle()
                    }
                }
            } else {
                bitmap
            }
        }
    }

    override fun isReady() = decoder != null && !decoder!!.isRecycled

    override fun recycle() {
        decoder!!.recycle()
    }
}
