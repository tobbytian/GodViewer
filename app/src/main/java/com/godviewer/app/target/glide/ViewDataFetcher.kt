package com.godviewer.app.target.glide

import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.view.View
import com.godviewer.app.shared.ViewSnapshot
import com.bumptech.glide.Priority
import com.bumptech.glide.load.DataSource
import com.bumptech.glide.load.data.DataFetcher
import java.util.concurrent.atomic.AtomicBoolean

class ViewDataFetcher(private val view: View) : DataFetcher<Bitmap> {
    private val handler = Handler(view.handler?.looper ?: Looper.getMainLooper())
    private val cancelled = AtomicBoolean(false)
    private var captureTask: Runnable? = null

    @Synchronized
    override fun loadData(priority: Priority, callback: DataFetcher.DataCallback<in Bitmap>) {
        if (cancelled.get()) return
        val task = Runnable {
            if (cancelled.get()) return@Runnable
            try {
                val bitmap = if (view.isAttachedToWindow) ViewSnapshot.capture(view) else null
                if (cancelled.get()) {
                    bitmap?.recycle()
                } else if (bitmap != null) {
                    callback.onDataReady(bitmap)
                } else {
                    callback.onLoadFailed(IllegalStateException("view snapshot unavailable"))
                }
            } catch (e: Exception) {
                if (!cancelled.get()) {
                    callback.onLoadFailed(e)
                }
            }
        }
        captureTask = task
        if (!handler.post(task)) {
            callback.onLoadFailed(IllegalStateException("view thread unavailable"))
        }
    }

    override fun cleanup() = cancel()

    @Synchronized
    override fun cancel() {
        cancelled.set(true)
        captureTask?.let(handler::removeCallbacks)
        captureTask = null
    }

    override fun getDataClass(): Class<Bitmap> = Bitmap::class.java

    override fun getDataSource(): DataSource = DataSource.MEMORY_CACHE
}
