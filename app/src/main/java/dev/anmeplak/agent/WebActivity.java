package dev.anmeplak.agent;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;
import android.webkit.JavascriptInterface;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

/** v28: web UI (assets/index.html) as the app's front door.
 *  The native agent computer stays in MainActivity, opened via the
 *  "حاسوب الوكيل" button through this bridge. */
public class WebActivity extends Activity {
    private WebView web;

    public class Bridge {
        @JavascriptInterface
        public void openNative() {
            runOnUiThread(() -> startActivity(new Intent(WebActivity.this, MainActivity.class)));
        }
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        web = new WebView(this);
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setAllowFileAccess(true);
        web.setWebViewClient(new WebViewClient());
        web.addJavascriptInterface(new Bridge(), "Android");
        setContentView(web);
        web.loadUrl("file:///android_asset/index.html");
    }

    @Override
    public void onBackPressed() {
        if (web != null && web.canGoBack()) web.goBack();
        else super.onBackPressed();
    }
}
