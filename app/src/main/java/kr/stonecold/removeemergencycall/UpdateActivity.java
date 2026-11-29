package kr.stonecold.removeemergencycall;

import android.app.Activity;
import android.os.Bundle;

public final class UpdateActivity extends Activity {
    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        boolean autoPrompt = getIntent() != null && getIntent().getBooleanExtra("auto_prompt", false);
        AppUpdater.checkAndPrompt(this, !autoPrompt, true);
    }

    @Override
    protected void onResume() {
        super.onResume();
        AppUpdater.onResume(this);
    }
}
