package com.danyu.scrollcapture;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.GestureDescription;
import android.content.ContentValues;
import android.graphics.Color;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.provider.MediaStore;
import android.util.DisplayMetrics;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * Reads the text the Discord app shows on screen (through Android's
 * accessibility API) while you scroll, and stitches it into a transcript.
 * Nothing is sent anywhere; files are written to Downloads/DiscordCapture.
 */
public class CaptureService extends AccessibilityService {

    /** Package names of the Discord app variants we read. */
    private static boolean isDiscord(CharSequence pkg) {
        return pkg != null && pkg.toString().startsWith("com.discord");
    }

    private static final long CAPTURE_DEBOUNCE_MS = 250;
    private static final long AUTO_STEP_MS = 1800;
    private static final int AUTO_GIVE_UP_AFTER = 8;

    static CaptureService instance;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Transcript transcript = new Transcript();

    private boolean recording = false;
    private boolean autoScrolling = false;
    private int autoNoProgress = 0;
    private int autoLastSize = 0;

    private WindowManager wm;
    private LinearLayout overlay;
    private WindowManager.LayoutParams overlayParams;
    private TextView statusView, recBtn, autoBtn;

    // ---------------------------------------------------------------- lifecycle

    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        instance = this;
        wm = (WindowManager) getSystemService(WINDOW_SERVICE);
        showOverlay();
    }

    @Override
    public void onDestroy() {
        stopAuto(null);
        hideOverlay();
        if (instance == this) instance = null;
        super.onDestroy();
    }

    @Override
    public void onInterrupt() {
        stopAuto(null);
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        if (!recording || event == null || !isDiscord(event.getPackageName())) return;
        handler.removeCallbacks(captureRunnable);
        handler.postDelayed(captureRunnable, CAPTURE_DEBOUNCE_MS);
    }

    private final Runnable captureRunnable = this::captureNow;

    // ---------------------------------------------------------------- reading the screen

    private void captureNow() {
        List<String> snap = readScreen();
        if (snap != null && !snap.isEmpty()) {
            transcript.merge(snap);
        }
        updateStatus();
    }

    private AccessibilityNodeInfo findDiscordRoot() {
        try {
            for (AccessibilityWindowInfo w : getWindows()) {
                if (w.getType() != AccessibilityWindowInfo.TYPE_APPLICATION) continue;
                AccessibilityNodeInfo r = w.getRoot();
                if (r != null && isDiscord(r.getPackageName())) return r;
            }
        } catch (Exception ignored) {
        }
        AccessibilityNodeInfo r = getRootInActiveWindow();
        if (r != null && isDiscord(r.getPackageName())) return r;
        return null;
    }

    /** The message list is taken to be the biggest scrollable thing on screen. */
    private AccessibilityNodeInfo findMessageList(AccessibilityNodeInfo root) {
        AccessibilityNodeInfo best = null;
        long bestArea = 0;
        List<AccessibilityNodeInfo> stack = new ArrayList<>();
        stack.add(root);
        Rect b = new Rect();
        int visited = 0;
        while (!stack.isEmpty() && visited++ < 5000) {
            AccessibilityNodeInfo n = stack.remove(stack.size() - 1);
            if (n == null) continue;
            if (n.isScrollable()) {
                n.getBoundsInScreen(b);
                long area = (long) b.width() * b.height();
                if (b.height() > b.width() / 2 && area > bestArea) {
                    bestArea = area;
                    best = n;
                }
            }
            for (int i = 0; i < n.getChildCount(); i++) stack.add(n.getChild(i));
        }
        return best;
    }

    /** Returns the message rows currently rendered, ordered top to bottom. */
    private List<String> readScreen() {
        AccessibilityNodeInfo root = findDiscordRoot();
        if (root == null) return null;

        List<String> out = new ArrayList<>();
        AccessibilityNodeInfo list = findMessageList(root);

        if (list == null) {
            // Fallback: every piece of text on screen becomes its own line.
            List<String> pieces = new ArrayList<>();
            collectPieces(root, pieces, 0);
            out.addAll(pieces);
            return out;
        }

        // Skip wrapper layers that have exactly one child.
        AccessibilityNodeInfo parent = list;
        for (int guard = 0; guard < 10 && parent.getChildCount() == 1; guard++) {
            AccessibilityNodeInfo c = parent.getChild(0);
            if (c == null || c.getChildCount() == 0) break;
            parent = c;
        }

        List<AccessibilityNodeInfo> kids = new ArrayList<>();
        for (int i = 0; i < parent.getChildCount(); i++) {
            AccessibilityNodeInfo c = parent.getChild(i);
            if (c != null) kids.add(c);
        }
        Collections.sort(kids, (a, z) -> {
            Rect ra = new Rect(), rz = new Rect();
            a.getBoundsInScreen(ra);
            z.getBoundsInScreen(rz);
            return Integer.compare(ra.top, rz.top);
        });

        for (AccessibilityNodeInfo kid : kids) {
            List<String> pieces = new ArrayList<>();
            collectPieces(kid, pieces, 0);
            if (!pieces.isEmpty()) out.add(String.join("\n", pieces));
        }
        return out;
    }

    /**
     * Collects the text and descriptions in a subtree, in reading order,
     * dropping pieces that are already contained in another piece
     * (Discord often labels a whole row AND each part of it).
     */
    private void collectPieces(AccessibilityNodeInfo n, List<String> pieces, int depth) {
        if (n == null || depth > 40) return;
        addPiece(pieces, n.getText());
        addPiece(pieces, n.getContentDescription());
        for (int i = 0; i < n.getChildCount(); i++) {
            collectPieces(n.getChild(i), pieces, depth + 1);
        }
    }

    private static void addPiece(List<String> pieces, CharSequence cs) {
        if (cs == null) return;
        String s = cs.toString().trim();
        if (s.isEmpty()) return;
        for (int i = 0; i < pieces.size(); i++) {
            String p = pieces.get(i);
            if (p.contains(s)) return; // already have it
            if (s.contains(p)) {       // new piece is a fuller version
                pieces.set(i, s);
                for (int j = pieces.size() - 1; j > i; j--) {
                    if (s.contains(pieces.get(j))) pieces.remove(j);
                }
                return;
            }
        }
        pieces.add(s);
    }

    // ---------------------------------------------------------------- auto-scroll

    private final Runnable autoStep = new Runnable() {
        @Override
        public void run() {
            if (!autoScrolling) return;
            captureNow();
            int size = transcript.size();
            if (size == autoLastSize) autoNoProgress++;
            else autoNoProgress = 0;
            autoLastSize = size;
            if (autoNoProgress >= AUTO_GIVE_UP_AFTER) {
                stopAuto("Auto-scroll stopped: no new messages. Probably the start of the chat.");
                return;
            }
            swipeTowardOlder();
            handler.postDelayed(this, AUTO_STEP_MS);
        }
    };

    /** Drags a finger downward over the message list, which reveals older messages. */
    private void swipeTowardOlder() {
        Rect b = new Rect();
        AccessibilityNodeInfo root = findDiscordRoot();
        AccessibilityNodeInfo list = root == null ? null : findMessageList(root);
        if (list != null) {
            list.getBoundsInScreen(b);
        } else {
            DisplayMetrics dm = getResources().getDisplayMetrics();
            b.set(0, dm.heightPixels / 6, dm.widthPixels, dm.heightPixels * 5 / 6);
        }
        float x = b.exactCenterX();
        float y1 = b.top + b.height() * 0.30f;
        float y2 = b.top + b.height() * 0.75f;

        // Don't drag across our own floating panel: move to the wider free side.
        if (overlay != null) {
            int[] loc = new int[2];
            overlay.getLocationOnScreen(loc);
            int ol = loc[0], or = loc[0] + overlay.getWidth();
            int ot = loc[1], ob = loc[1] + overlay.getHeight();
            boolean overlapsY = ob > y1 && ot < y2;
            if (overlapsY && x >= ol - dp(16) && x <= or + dp(16)) {
                int leftSpace = ol - b.left, rightSpace = b.right - or;
                x = rightSpace >= leftSpace ? (or + b.right) / 2f : (b.left + ol) / 2f;
            }
        }
        Path p = new Path();
        p.moveTo(x, y1);
        p.lineTo(x, y2);
        GestureDescription g = new GestureDescription.Builder()
                .addStroke(new GestureDescription.StrokeDescription(p, 0, 700))
                .build();
        dispatchGesture(g, null, null);
    }

    private void startAuto() {
        if (findDiscordRoot() == null) {
            toast("Open a Discord chat first.");
            return;
        }
        setRecording(true);
        autoScrolling = true;
        autoNoProgress = 0;
        autoLastSize = transcript.size();
        handler.post(autoStep);
        updateStatus();
    }

    private void stopAuto(String msg) {
        autoScrolling = false;
        handler.removeCallbacks(autoStep);
        if (msg != null) toast(msg);
        updateStatus();
    }

    // ---------------------------------------------------------------- saving

    private Uri writeDownload(String name, String text) throws Exception {
        ContentValues v = new ContentValues();
        v.put(MediaStore.Downloads.DISPLAY_NAME, name);
        v.put(MediaStore.Downloads.MIME_TYPE, "text/plain");
        v.put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/DiscordCapture");
        Uri uri = getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v);
        if (uri == null) throw new IllegalStateException("Could not create file");
        try (OutputStream os = getContentResolver().openOutputStream(uri)) {
            if (os == null) throw new IllegalStateException("Could not open file");
            os.write(text.getBytes(StandardCharsets.UTF_8));
        }
        return uri;
    }

    private static String stamp() {
        return new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date());
    }

    private void saveTranscript() {
        if (transcript.size() == 0) {
            toast("Nothing captured yet. Tap REC, then scroll in Discord.");
            return;
        }
        String name = "discord_" + stamp() + ".txt";
        String header = "Discord capture saved "
                + new SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(new Date())
                + " (" + transcript.size() + " messages, oldest first)\n"
                + "========================================\n\n";
        try {
            writeDownload(name, header + transcript.toText());
            toast("Saved Downloads/DiscordCapture/" + name);
        } catch (Exception e) {
            toast("Save failed: " + e.getMessage());
        }
    }

    /** Writes the raw structure of the current Discord screen, for troubleshooting. */
    private void dumpTree() {
        AccessibilityNodeInfo root = findDiscordRoot();
        if (root == null) {
            toast("Open Discord first, then tap DUMP.");
            return;
        }
        StringBuilder sb = new StringBuilder();
        AccessibilityNodeInfo list = findMessageList(root);
        Rect lb = new Rect();
        if (list != null) list.getBoundsInScreen(lb);
        sb.append("Message list guess: ").append(list == null ? "none" : lb.toShortString()).append("\n\n");
        dumpNode(root, sb, 0);
        String name = "tree_" + stamp() + ".txt";
        try {
            writeDownload(name, sb.toString());
            toast("Saved Downloads/DiscordCapture/" + name);
        } catch (Exception e) {
            toast("Dump failed: " + e.getMessage());
        }
    }

    private void dumpNode(AccessibilityNodeInfo n, StringBuilder sb, int depth) {
        if (n == null || depth > 60) return;
        Rect b = new Rect();
        n.getBoundsInScreen(b);
        for (int i = 0; i < depth; i++) sb.append("  ");
        sb.append(n.getClassName());
        if (n.getViewIdResourceName() != null) sb.append(" id=").append(n.getViewIdResourceName());
        if (n.getText() != null) sb.append(" text=\"").append(n.getText()).append('"');
        if (n.getContentDescription() != null) sb.append(" desc=\"").append(n.getContentDescription()).append('"');
        if (n.isScrollable()) sb.append(" [scrollable]");
        sb.append(' ').append(b.toShortString()).append('\n');
        for (int i = 0; i < n.getChildCount(); i++) dumpNode(n.getChild(i), sb, depth + 1);
    }

    // ---------------------------------------------------------------- floating controls

    private int dp(int v) {
        return (int) TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v,
                getResources().getDisplayMetrics());
    }

    private TextView makeButton(String label) {
        TextView t = new TextView(this);
        t.setText(label);
        t.setTextColor(Color.WHITE);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        t.setGravity(Gravity.CENTER);
        t.setPadding(dp(8), dp(8), dp(8), dp(8));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0xFF4E5058);
        bg.setCornerRadius(dp(6));
        t.setBackground(bg);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        lp.setMargins(dp(3), dp(3), dp(3), dp(3));
        t.setLayoutParams(lp);
        return t;
    }

    private LinearLayout row(View... views) {
        LinearLayout r = new LinearLayout(this);
        r.setOrientation(LinearLayout.HORIZONTAL);
        for (View v : views) r.addView(v);
        return r;
    }

    void showOverlay() {
        if (overlay != null || wm == null) return;

        overlay = new LinearLayout(this);
        overlay.setOrientation(LinearLayout.VERTICAL);
        overlay.setPadding(dp(6), dp(6), dp(6), dp(6));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0xE0202225);
        bg.setCornerRadius(dp(10));
        overlay.setBackground(bg);

        statusView = new TextView(this);
        statusView.setTextColor(Color.WHITE);
        statusView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        statusView.setPadding(dp(6), dp(4), dp(6), dp(6));
        overlay.addView(statusView);

        recBtn = makeButton("REC");
        autoBtn = makeButton("AUTO ▲");
        TextView saveBtn = makeButton("SAVE");
        TextView clrBtn = makeButton("CLEAR");
        TextView dumpBtn = makeButton("DUMP");
        TextView hideBtn = makeButton("HIDE");

        overlay.addView(row(recBtn, autoBtn, saveBtn));
        overlay.addView(row(clrBtn, dumpBtn, hideBtn));

        recBtn.setOnClickListener(v -> {
            if (recording) stopAuto(null);
            setRecording(!recording);
        });
        autoBtn.setOnClickListener(v -> {
            if (autoScrolling) stopAuto("Auto-scroll stopped.");
            else startAuto();
        });
        saveBtn.setOnClickListener(v -> saveTranscript());
        clrBtn.setOnClickListener(v -> toast("Hold CLEAR to erase what's been captured."));
        clrBtn.setOnLongClickListener(v -> {
            stopAuto(null);
            transcript.clear();
            updateStatus();
            toast("Cleared.");
            return true;
        });
        dumpBtn.setOnClickListener(v -> dumpTree());
        hideBtn.setOnClickListener(v -> {
            toast("Controls hidden. Open the Discord Capture app to show them again.");
            hideOverlay();
        });

        // Drag the panel by its status line.
        statusView.setOnTouchListener(new View.OnTouchListener() {
            float downX, downY;
            int startX, startY;

            @Override
            public boolean onTouch(View v, MotionEvent e) {
                switch (e.getAction()) {
                    case MotionEvent.ACTION_DOWN:
                        downX = e.getRawX();
                        downY = e.getRawY();
                        startX = overlayParams.x;
                        startY = overlayParams.y;
                        return true;
                    case MotionEvent.ACTION_MOVE:
                        overlayParams.x = startX + (int) (e.getRawX() - downX);
                        overlayParams.y = startY + (int) (e.getRawY() - downY);
                        wm.updateViewLayout(overlay, overlayParams);
                        return true;
                }
                return false;
            }
        });

        overlayParams = new WindowManager.LayoutParams(
                dp(240),
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
                PixelFormat.TRANSLUCENT);
        overlayParams.gravity = Gravity.TOP | Gravity.START;
        overlayParams.x = dp(8);
        overlayParams.y = dp(120);

        try {
            wm.addView(overlay, overlayParams);
        } catch (Exception e) {
            overlay = null;
            toast("Couldn't show controls: " + e.getMessage());
            return;
        }
        updateStatus();
    }

    void hideOverlay() {
        if (overlay != null && wm != null) {
            try {
                wm.removeView(overlay);
            } catch (Exception ignored) {
            }
        }
        overlay = null;
    }

    private void setRecording(boolean on) {
        recording = on;
        if (on) handler.post(captureRunnable);
        updateStatus();
    }

    private void updateStatus() {
        if (overlay == null) return;
        String state = autoScrolling ? "● auto-scrolling" : recording ? "● recording" : "paused";
        statusView.setText("⠿ " + transcript.size() + " msgs · " + state);
        recBtn.setText(recording ? "PAUSE" : "REC");
        autoBtn.setText(autoScrolling ? "STOP" : "AUTO ▲");
        int c = recording ? 0xFFDA373C : 0xFF4E5058;
        ((GradientDrawable) recBtn.getBackground()).setColor(c);
    }

    private void toast(String s) {
        Toast.makeText(this, s, Toast.LENGTH_LONG).show();
    }
}
