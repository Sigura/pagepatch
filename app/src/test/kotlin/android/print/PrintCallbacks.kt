package android.print

/** The print callbacks' constructors are package-private: tests make theirs from this package. */
class LayoutRecorder : PrintDocumentAdapter.LayoutResultCallback() {
    var info: PrintDocumentInfo? = null

    override fun onLayoutFinished(info: PrintDocumentInfo, changed: Boolean) {
        this.info = info
    }
}

class WriteRecorder : PrintDocumentAdapter.WriteResultCallback() {
    @Volatile var pages: Array<PageRange>? = null
    @Volatile var failure: CharSequence? = null
    @Volatile var cancelled = false

    override fun onWriteFinished(pages: Array<PageRange>) {
        this.pages = pages
    }

    override fun onWriteFailed(error: CharSequence?) {
        failure = error ?: "failed"
    }

    override fun onWriteCancelled() {
        cancelled = true
    }
}
