package com.danyu.scrollcapture;

import android.app.Activity;
import android.content.ComponentName;
import android.content.Intent;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Bundle;
import android.provider.Settings;
import android.text.TextUtils;
import android.util.TypedValue;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

public class MainActivity extends Activity {

    private TextView status;

    private int dp(int v) {
        return (int) TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v,
                getResources().getDisplayMetrics());
    }

    private TextView text(LinearLayout parent, String s, float sp, boolean bold) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        if (bold) t.setTypeface(Typeface.DEFAULT_BOLD);
        t.setPadding(0, dp(6), 0, dp(6));
        parent.addView(t);
        return t;
    }

    private Button button(LinearLayout parent, String label, Runnable action) {
        Button b = new Button(this);
        b.setText(label);
        b.setAllCaps(false);
        b.setOnClickListener(v -> action.run());
        parent.addView(b);
        return b;
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        ScrollView scroll = new ScrollView(this);
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setPadding(dp(20), dp(24), dp(20), dp(24));
        scroll.addView(col);

        text(col, "Discord Capture", 24, true);
        status = text(col, "", 16, true);

        text(col, "1. Turn on the service", 17, true);
        text(col, "Accessibility → Downloaded apps (or Installed services) → Discord Capture → On.\n\n"
                + "If the switch is greyed out (\"Restricted setting\"), tap \"Allow restricted "
                + "settings\" first: App info → ⋮ menu (top right) → Allow restricted settings. "
                + "Then try again.", 14, false);
        button(col, "Open Accessibility settings",
                () -> startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)));
        button(col, "Open App info (for restricted settings)", () -> {
            Intent i = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.parse("package:" + getPackageName()));
            startActivity(i);
        });

        text(col, "2. Capture", 17, true);
        text(col, "Open a Discord channel or DM. A small floating panel appears:\n\n"
                + "• REC – start reading the screen. Scroll slowly through the chat.\n"
                + "• AUTO ▲ – scrolls up toward older messages by itself until it reaches the start.\n"
                + "• SAVE – writes a .txt file to Downloads/DiscordCapture.\n"
                + "• CLEAR (hold) – erase what's captured, to start a new chat.\n"
                + "• DUMP – saves the raw screen structure. Send it to whoever's helping you "
                + "fix the output if messages come out jumbled.\n"
                + "• Drag the panel by its top line.\n\n"
                + "Tip: scroll steadily rather than flinging. If you go too fast, the file "
                + "marks the spot with \"possible gap\".", 14, false);
        button(col, "Show floating panel", () -> {
            if (CaptureService.instance == null) {
                Toast.makeText(this, "Turn on the service first (step 1).", Toast.LENGTH_LONG).show();
            } else {
                CaptureService.instance.showOverlay();
                Toast.makeText(this, "Panel shown.", Toast.LENGTH_SHORT).show();
            }
        });
        button(col, "Open Discord", () -> {
            Intent i = getPackageManager().getLaunchIntentForPackage("com.discord");
            if (i != null) startActivity(i);
            else Toast.makeText(this, "Discord app not found.", Toast.LENGTH_LONG).show();
        });

        text(col, "Everything stays on this phone. The app has no internet permission.", 13, false);

        setContentView(scroll);
    }

    @Override
    protected void onResume() {
        super.onResume();
        boolean on = isServiceEnabled();
        status.setText(on ? "✅ Service is on" : "⚠️ Service is off – do step 1");
        status.setTextColor(on ? 0xFF2E7D32 : 0xFFC62828);
    }

    private boolean isServiceEnabled() {
        String enabled = Settings.Secure.getString(getContentResolver(),
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
        if (TextUtils.isEmpty(enabled)) return false;
        ComponentName me = new ComponentName(this, CaptureService.class);
        for (String s : enabled.split(":")) {
            ComponentName c = ComponentName.unflattenFromString(s);
            if (me.equals(c)) return true;
        }
        return false;
    }
}
