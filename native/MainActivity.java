package com.muminalmujahid.apvilo;

import android.os.Bundle;
import android.webkit.WebView;
import com.getcapacitor.BridgeActivity;

public class MainActivity extends BridgeActivity {
    @Override
    public void onCreate(Bundle savedInstanceState) {
        registerPlugin(AppManagerPlugin.class);
        super.onCreate(savedInstanceState);
    }

    // Back button: go to the previous screen; leave the app only from the first one
    @Override
    public void onBackPressed() {
        WebView web = getBridge() == null ? null : getBridge().getWebView();
        if (web != null && web.canGoBack()) web.goBack();
        else super.onBackPressed();
    }
}
