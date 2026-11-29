package com.pdftreasury.scanpress

import android.app.Application
import com.pdftreasury.core.convert.OfficeConverters
import org.opencv.android.OpenCVLoader

class ScanPressApp : Application() {
    override fun onCreate() {
        super.onCreate()
        check(OpenCVLoader.initLocal()) { "OpenCV failed to load" }
        Session.init(this)
    }
}

/** App-wide singletons. */
object Session {
    lateinit var app: Application
        private set
    lateinit var settings: AppSettings
        private set

    fun init(a: Application) {
        app = a
        settings = AppSettings(a)
        PdfKit.init(a)
        OfficeConverters.register()
        AndroidConverters.register(a)
    }
}

fun humanSize(n: Long): String = when {
    n < 1024 -> "$n B"
    n < 1024 * 1024 -> "%.1f KB".format(n / 1024.0)
    else -> "%.2f MB".format(n / 1024.0 / 1024.0)
}
