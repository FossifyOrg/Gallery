package org.fossify.gallery.helpers

import android.graphics.Bitmap
import android.graphics.Matrix
import com.bumptech.glide.load.engine.bitmap_recycle.BitmapPool
import com.bumptech.glide.load.resource.bitmap.BitmapTransformation
import java.security.MessageDigest

class RotateTransformation(var degrees: Int) : BitmapTransformation() {
    companion object {
        private const val ID = "org.fossify.gallery.helpers.RotateTransformation"
    }

    override fun updateDiskCacheKey(messageDigest: MessageDigest) {
        messageDigest.update("$ID$degrees".toByteArray(CHARSET))
    }

    override fun equals(other: Any?) = other is RotateTransformation && other.degrees == degrees

    override fun hashCode() = ID.hashCode() * 31 + degrees

    override fun transform(pool: BitmapPool, toTransform: Bitmap, outWidth: Int, outHeight: Int): Bitmap {
        val matrix = Matrix()
        matrix.postRotate(degrees.toFloat())
        return Bitmap.createBitmap(toTransform, 0, 0, toTransform.width, toTransform.height, matrix, true)
    }
}
