package com.muminalmujahid.aplivo;

import android.os.Bundle;
import com.getcapacitor.BridgeActivity;

public class MainActivity extends BridgeActivity {
    @Override
    public void onCreate(Bundle savedInstanceState) {
        registerPlugin(AppManagerPlugin.class);
        super.onCreate(savedInstanceState);
    }
}
