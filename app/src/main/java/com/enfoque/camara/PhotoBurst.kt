package com.enfoque.camara

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.ExifInterface
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import java.io.ByteArrayInputStream

/** Modos de ráfaga: cuántas fotos, cuánto subexponer y cuánto levantar las sombras. */
enum class BurstMode(val label: String, val frames: Int, val ev: Float, val shadowGain: Float, val suffix: String) {
    NONE("Normal", 1, 0f, 1f, ""),
    HDR("HDR+", 6, -1f, 1.8f, "_HDR"),
    NIGHT("Noche", 9, 0f, 1.35f, "_NOCHE")
}

object PhotoBurst {
    private class BitmapImage(val bmp: Bitmap) : BurstMerge.Image {
        override val width get() = bmp.width
        override val height get() = bmp.height
        override fun read(dst: IntArray, x: Int, y: Int, w: Int, h: Int) = bmp.getPixels(dst, 0, w, x, y, w, h)
    }

    /** Fusiona los JPEG de la ráfaga y guarda el resultado en DCIM/[album]. */
    fun process(
        context: Context, jpegs: List<ByteArray>, rotation: Int, mirror: Boolean, mode: BurstMode,
        quality: Int, album: String, stamp: String, progress: (Int) -> Unit
    ): Uri {
        val opts = BitmapFactory.Options().apply {
            inJustDecodeBounds = true
            BitmapFactory.decodeByteArray(jpegs[0], 0, jpegs[0].size, this)
            val pixels = outWidth.toLong() * outHeight
            inSampleSize = if (pixels > 17_000_000L) 2 else 1
            inJustDecodeBounds = false
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val frames = ArrayList<Bitmap>()
        var out: Bitmap? = null
        try {
            for (j in jpegs) frames.add(BitmapFactory.decodeByteArray(j, 0, j.size, opts) ?: error("foto ilegible"))
            val result = Bitmap.createBitmap(frames[0].width, frames[0].height, Bitmap.Config.ARGB_8888)
            out = result
            val threads = Runtime.getRuntime().availableProcessors().coerceIn(2, 6)
            BurstMerge.merge(frames.map { BitmapImage(it) }, { rows, y, h ->
                result.setPixels(rows, 0, result.width, 0, y, result.width, h)
            }, mode.shadowGain, threads, progress)
            return save(context, result, jpegs[0], rotation, mirror, quality, album, "ENF_$stamp${mode.suffix}.jpg")
        } finally {
            frames.forEach { it.recycle() }
            out?.recycle()
        }
    }

    private fun save(
        context: Context, bmp: Bitmap, source: ByteArray, rotation: Int, mirror: Boolean,
        quality: Int, album: String, name: String
    ): Uri {
        val resolver = context.contentResolver
        val cv = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg")
            put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DCIM + "/" + album)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, cv) ?: error("no se pudo crear el archivo")
        try {
            resolver.openOutputStream(uri)!!.use { bmp.compress(Bitmap.CompressFormat.JPEG, quality, it) }
            resolver.openFileDescriptor(uri, "rw")!!.use { fd ->
                val from = ExifInterface(ByteArrayInputStream(source))
                val to = ExifInterface(fd.fileDescriptor)
                for (tag in listOf(
                    ExifInterface.TAG_DATETIME, ExifInterface.TAG_DATETIME_ORIGINAL, ExifInterface.TAG_MAKE,
                    ExifInterface.TAG_MODEL, ExifInterface.TAG_FOCAL_LENGTH, ExifInterface.TAG_F_NUMBER,
                    ExifInterface.TAG_EXPOSURE_TIME, ExifInterface.TAG_ISO_SPEED_RATINGS
                )) from.getAttribute(tag)?.let { to.setAttribute(tag, it) }
                val orientation = when (rotation) {
                    90 -> if (mirror) ExifInterface.ORIENTATION_TRANSPOSE else ExifInterface.ORIENTATION_ROTATE_90
                    180 -> if (mirror) ExifInterface.ORIENTATION_FLIP_VERTICAL else ExifInterface.ORIENTATION_ROTATE_180
                    270 -> if (mirror) ExifInterface.ORIENTATION_TRANSVERSE else ExifInterface.ORIENTATION_ROTATE_270
                    else -> if (mirror) ExifInterface.ORIENTATION_FLIP_HORIZONTAL else ExifInterface.ORIENTATION_NORMAL
                }
                to.setAttribute(ExifInterface.TAG_ORIENTATION, orientation.toString())
                to.saveAttributes()
            }
            resolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
            return uri
        } catch (e: Exception) {
            resolver.delete(uri, null, null)
            throw e
        }
    }
}
