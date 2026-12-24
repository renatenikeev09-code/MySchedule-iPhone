package ru.derevnya.myschedule;

import android.app.Activity;
import android.net.Uri;
import android.os.Bundle;
import android.content.Intent;
import androidx.browser.customtabs.CustomTabsIntent;

public final class MainActivity extends Activity {
    private static final Uri HOME = Uri.parse("https://myschedule-j5.duckdns.org/");

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        try {
            CustomTabsIntent tabs = new CustomTabsIntent.Builder()
                .setShowTitle(true)
                .build();
            tabs.launchUrl(this, HOME);
        } catch (Exception error) {
            Intent browser = new Intent(Intent.ACTION_VIEW, HOME);
            startActivity(browser);
        }
        finish();
    }
}
