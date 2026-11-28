package com.soothingtech.glean;

import android.os.Bundle;
import com.getcapacitor.BridgeActivity;

public class MainActivity extends BridgeActivity {

    @Override
    public void onCreate(Bundle savedInstanceState) {
        registerPlugin(GleanNativePlugin.class);
        super.onCreate(savedInstanceState);
    }
}
