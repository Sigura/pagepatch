package com.pagepatch.crash

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.os.Bundle
import android.os.Process
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import com.pagepatch.AppTheme
import com.pagepatch.MainActivity
import com.pagepatch.R
import java.io.File
import kotlin.system.exitProcess

/**
 * The crash screen, as Media Viewer's: it runs in its own `:crash` process, so it works even when the app can't
 * start. It shows the report, offers to copy or share it (there is no network: the user sends it), to clear what
 * can be rebuilt, and to restart, which finds unsaved edits under "Unsaved changes".
 */
class CrashActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val report = CrashHandler.takeReport(this) ?: getString(R.string.crash_no_details)
        // The first line after the header block is the exception itself.
        val summary = report.substringAfter("\n\n", report).lineSequence().firstOrNull().orEmpty()
        setContent { AppTheme { Surface(Modifier.fillMaxSize()) { CrashScreen(summary, report) } } }
    }

    @OptIn(ExperimentalLayoutApi::class)
    @Composable
    private fun CrashScreen(summary: String, report: String) {
        Column(Modifier.windowInsetsPadding(WindowInsets.safeDrawing).padding(16.dp).testTag("crash-screen"), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(stringResource(R.string.crash_title), style = MaterialTheme.typography.headlineSmall)
            Text(summary, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
            Text(stringResource(R.string.crash_text), style = MaterialTheme.typography.bodyMedium)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = ::restart) { Text(stringResource(R.string.crash_restart)) }
                OutlinedButton(onClick = { CrashHandler.clearCaches(this@CrashActivity); restart() }) { Text(stringResource(R.string.crash_clear)) }
                TextButton(onClick = { share(report) }) { Text(stringResource(R.string.share)) }
                TextButton(onClick = { copy(report) }) { Text(stringResource(R.string.crash_copy)) }
                if (intent.isSentFile()) {
                    TextButton(onClick = ::restart) { Text(stringResource(R.string.crash_close_open)) }
                } else {
                    TextButton(onClick = ::quit) { Text(stringResource(R.string.close)) }
                }
            }
            Surface(color = MaterialTheme.colorScheme.surfaceVariant, shape = RoundedCornerShape(8.dp), modifier = Modifier.fillMaxWidth().weight(1f)) {
                Text(
                    report,
                    fontFamily = FontFamily.Monospace,
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.verticalScroll(rememberScrollState()).horizontalScroll(rememberScrollState()).padding(12.dp).testTag("crash-report"),
                )
            }
        }
    }

    private fun copy(report: String) {
        getSystemService(ClipboardManager::class.java)?.setPrimaryClip(ClipData.newPlainText("PagePatch crash", report))
        Toast.makeText(this, R.string.crash_copied, Toast.LENGTH_SHORT).show()
    }

    /** As a text file through the app's FileProvider, the way Share sends a document. */
    private fun share(report: String) {
        val file = File(cacheDir, "share/pagepatch-crash.txt").apply { parentFile!!.mkdirs(); writeText(report) }
        val uri = FileProvider.getUriForFile(this, "$packageName.files", file)
        val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_STREAM, uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        startActivity(Intent.createChooser(send, getString(R.string.share_with)))
    }

    private fun restart() {
        startActivity(passOn(intent, this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
        quit()
    }

    private fun quit() {
        finishAndRemoveTask()
        Process.killProcess(Process.myPid())
        exitProcess(0)
    }

    companion object {
        private const val GRANTS = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION

        /** An "Open with" or share, not the launcher's start. */
        private fun Intent.isSentFile() = action != null && action != Intent.ACTION_MAIN

        /**
         * `sent` aimed at `target`, when it carries a file sent to the app; else a plain start of `target`. The copy
         * keeps the data, clip and grant flags: a temporary grant belongs to the activity that received it, and is
         * handed on only by starting the next one with the same flags. MainActivity sends a file that arrives while a
         * crash is pending to the crash screen this way, and the crash screen sends it back on Restart or Close.
         */
        fun passOn(sent: Intent?, context: android.content.Context, target: Class<*>): Intent =
            if (sent != null && sent.isSentFile()) Intent(sent).setClass(context, target).setFlags(sent.flags and GRANTS) else Intent(context, target)
    }
}
