package io.github.jesseracine.interstitialdiary

import android.content.res.Configuration
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.provider.DocumentsContract
import android.util.Base64
import android.view.View
import android.webkit.JavascriptInterface
import android.webkit.WebView
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import java.io.OutputStream

// Replaces the MainActivity that `tauri android init` generates (the build workflow copies this file over it).
//
// Android draws the app under the status bar, the camera cutout and the navigation bar ("edge to edge"). The web app
// knows nothing about those, so its header ended up under the clock. Here the web view is pushed in by exactly the
// space those take, and by the keyboard when it is open, and the strip behind the bars gets the web app's background
// color so it looks like part of the page.
//
// It also gives the web app a way to save files (Settings > Export), which the web view alone can't do well: see ZipSaver.
class MainActivity : TauriActivity() {
  private val saver = ZipSaver()
  private val createZip = registerForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { uri ->
    saver.chosen(uri)
  }
  @Volatile private var journalView: WebView? = null

  override fun onWebViewCreate(webView: WebView) {
    super.onWebViewCreate(webView)
    journalView = webView
    webView.addJavascriptInterface(saver, "InterstitialSaver")
  }

  override fun onCreate(savedInstanceState: Bundle?) {
    enableEdgeToEdge()
    removeSavedSite() // before the web view exists
    super.onCreate(savedInstanceState)

    val content = findViewById<View>(android.R.id.content)
    ViewCompat.setOnApplyWindowInsetsListener(content) { view, insets ->
      val taken = insets.getInsets(
        WindowInsetsCompat.Type.systemBars() or
          WindowInsetsCompat.Type.displayCutout() or
          WindowInsetsCompat.Type.ime()
      )
      view.setPadding(taken.left, taken.top, taken.right, taken.bottom)
      WindowInsetsCompat.CONSUMED
    }
    paintBackground()
  }

  // Earlier builds of the web app saved a copy of the site in the web view (a "service worker" and its cache) so that it
  // could work offline. Here the whole site is already inside the app, so that copy only hides new versions: the old one
  // is served first, and it can never be replaced, because the web view's update check for it goes to the real network
  // instead of through the app. The web app no longer creates one (src/lib/nativeApp.ts); this deletes any left behind
  // by an older build. Only that folder: the journal's own database and everything else stay. It runs once per process,
  // before the first web view (a later activity restart in the same process would find the folder in use). Errors are
  // ignored: a copy that cannot be removed is no worse than before, and a missing folder is the normal case.
  private fun removeSavedSite() {
    if (savedSiteChecked) return
    savedSiteChecked = true
    try {
      java.io.File(applicationInfo.dataDir, "app_webview/Default/Service Worker").deleteRecursively()
    } catch (ignored: Exception) {
      // see above: nothing to do
    }
  }

  companion object {
    private var savedSiteChecked = false
  }

  // The manifest keeps the activity alive when the phone switches between light and dark, so repaint here.
  override fun onConfigurationChanged(newConfig: Configuration) {
    super.onConfigurationChanged(newConfig)
    paintBackground()
  }

  // The web app's --bg colors (index.css): light and dark, following the phone's setting like the status bar icons do.
  private fun paintBackground() {
    val night = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
    window.decorView.setBackgroundColor(Color.parseColor(if (night) "#161513" else "#f7f5f1"))
  }

  // Saving an export zip (the web app's src/lib/saveFile.ts uses this as window.InterstitialSaver). In the web view a
  // plain download does nothing, and the browser's own save dialog loses the file name (the file came out as
  // "invalid.zip"). So the web app calls begin(name): Android's Save dialog opens with the name filled in; the web app
  // polls status() until a file is chosen ("open"), or "canceled" / "error: ..."; then sends the bytes as base64 in
  // chunks with write(), and finish() closes the file. abort() closes and deletes a half-written one, and so does a
  // finish() that fails. One save at a time. The methods run on the web view's own background thread, so the dialog is
  // opened on the main thread.
  // Only the journal's own page (tauri.localhost) may open the dialog.
  inner class ZipSaver {
    @Volatile private var state = "idle"
    @Volatile private var file: Uri? = null
    @Volatile private var out: OutputStream? = null

    @JavascriptInterface
    fun begin(name: String): Boolean {
      synchronized(this) {
        if (state == "picking" || state == "open") return false
        state = "picking"
      }
      runOnUiThread {
        val host = journalView?.url?.let { Uri.parse(it).host }
        if (host != "tauri.localhost") {
          state = "error: Saving is only for the journal itself."
          return@runOnUiThread
        }
        try {
          createZip.launch(name)
        } catch (e: Exception) {
          state = "error: " + (e.message ?: "The Save dialog could not open.")
        }
      }
      return true
    }

    // On the main thread, when the Save dialog closes: the chosen file, or null when canceled.
    fun chosen(uri: Uri?) {
      if (uri == null) {
        state = "canceled"
        return
      }
      try {
        out = contentResolver.openOutputStream(uri, "wt") ?: throw java.io.IOException("The file could not be opened.")
        file = uri
        state = "open"
      } catch (e: Exception) {
        state = "error: " + (e.message ?: "The file could not be opened.")
      }
    }

    @JavascriptInterface
    fun status(): String = state

    @JavascriptInterface
    fun write(base64: String): String {
      val o = out ?: return "No file is open."
      return try {
        o.write(Base64.decode(base64, Base64.DEFAULT))
        ""
      } catch (e: Exception) {
        e.message ?: "The file could not be written."
      }
    }

    @JavascriptInterface
    fun finish(): String {
      val o = out ?: return "No file is open."
      try {
        o.close()
      } catch (e: Exception) {
        abort() // the file is not complete: delete it while it is still known which one it is
        return e.message ?: "The file could not be finished."
      }
      out = null
      file = null
      state = "idle"
      return ""
    }

    @JavascriptInterface
    fun abort() {
      try {
        out?.close()
      } catch (ignored: Exception) {
        // closing a broken file: nothing more to do
      }
      file?.let {
        try {
          DocumentsContract.deleteDocument(contentResolver, it)
        } catch (ignored: Exception) {
          // a half-written file that can't be deleted stays; the person can delete it
        }
      }
      out = null
      file = null
      state = "idle"
    }
  }
}
