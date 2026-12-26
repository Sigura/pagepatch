package com.pagepatch

import android.app.Application
import com.pagepatch.crash.CrashHandler
import com.pagepatch.crash.PdfGuard
import com.pagepatch.render.PageRenderer
import com.pagepatch.render.PdfPageRenderer
import java.io.File

/** The application; tests replace the renderer, which needs the platform's PDF library. */
open class PagepatchApp : Application() {
    override fun onCreate() {
        super.onCreate()
        // The crash screen's own process needs nothing else.
        if (CrashHandler.isCrashProcess() || !catchCrashes) return
        CrashHandler.install(this)
        CrashHandler.checkNativeCrash(this)
        PdfGuard.init(filesDir, CrashHandler.lastExitWasNativeCrash(this))
    }


    /** Off in the JVM tests, where the handler would end the test run instead of failing a test. */
    protected open val catchCrashes = true

    open fun renderer(file: File): PageRenderer = PdfPageRenderer(file)
}
