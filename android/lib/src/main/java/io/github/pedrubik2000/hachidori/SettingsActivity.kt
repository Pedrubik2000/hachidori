package io.github.pedrubik2000.hachidori

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.webkit.ValueCallback
import android.webkit.WebView
import android.widget.FrameLayout

class SettingsActivity : Activity() {
    private var view: WebView? = null
    private var chooser: ValueCallback<Array<Uri>>? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val hachidori = Hachidori.get(this)
        if (hachidori.hub() == null) {
            finish()
            return
        }
        val page = hachidori.newWebView(this, 2, true, { callback, params ->
            chooser?.onReceiveValue(null)
            chooser = callback
            startActivityForResult(params.createIntent(), 1)
            true
        }).also { view = it }
        setContentView(FrameLayout(this).apply {
            fitsSystemWindows = true
            addView(page, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        })
        page.loadUrl(HD_BASE + "settings.html")
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        chooser?.onReceiveValue(android.webkit.WebChromeClient.FileChooserParams.parseResult(resultCode, data))
        chooser = null
    }

    override fun onPause() {
        Hachidori.get(this).flush()
        super.onPause()
    }

    override fun onBackPressed() {
        val page = view
        val hub = Hachidori.get(this).hub()
        if (page != null && hub != null && hub.busy(page)) moveTaskToBack(true) else finish()
    }

    override fun onDestroy() {
        view?.let { page ->
            Hachidori.get(this).hub()?.dropView(page)
            page.destroy()
            Hachidori.get(this).scheduleTrim()
        }
        view = null
        super.onDestroy()
    }
}
