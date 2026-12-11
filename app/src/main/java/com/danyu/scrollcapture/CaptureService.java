package com.danyu.scrollcapture;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.GestureDescription;
import android.accessibilityservice.AccessibilityService.GestureResultCallback;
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

    private static final long CAPTURE_DEBOUNCE_MS = 150;
    /** Wait after each auto-scroll drag for Discord to draw (or load) messages. */
    private static final long AUTO_SETTLE_MS = 450;
    private static final int AUTO_GIVE_UP_AFTER = 12;

    static CaptureService instance;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Transcript transcript = new Transcript();

    private boolean recording = false;
    private boolean autoScrolling = false;
    private int autoNoProgress = 0;
    private int autoLastSize = 0;
    private boolean reachedStart = false;
    private String channelName = null;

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

    private static final String ID = "com.discord:id/";

    private void captureNow() {
        List<String> snap = readScreen();
        if (snap != null && !snap.isEmpty()) {
            if (transcript.size() == 0 && channelName == null) channelName = findChannelName();
            transcript.merge(snap);
            for (String r : snap) {
                if (r.startsWith("O" + Render.SEP) && r.contains("This is the very beginning of")) {
                    reachedStart = true;
                }
            }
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

    /**
     * Finds the chat's message list: the parent list of the rows that hold a
     * message body (Discord id "accessories_view"). Falls back to the biggest
     * scrollable list if no message is on screen.
     */
    private AccessibilityNodeInfo findMessageList(AccessibilityNodeInfo root) {
        List<AccessibilityNodeInfo> bodies = root.findAccessibilityNodeInfosByViewId(ID + "accessories_view");
        if (bodies != null) {
            for (AccessibilityNodeInfo body : bodies) {
                AccessibilityNodeInfo row = body.getParent();
                AccessibilityNodeInfo list = row == null ? null : row.getParent();
                if (list != null && list.isScrollable()) return list;
            }
        }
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

    private static boolean canScroll(AccessibilityNodeInfo n, AccessibilityNodeInfo.AccessibilityAction a) {
        List<AccessibilityNodeInfo.AccessibilityAction> actions = n.getActionList();
        return actions != null && actions.contains(a);
    }

    /** Returns the encoded message rows currently on screen, top to bottom. */
    private List<String> readScreen() {
        AccessibilityNodeInfo root = findDiscordRoot();
        if (root == null) return null;
        AccessibilityNodeInfo list = findMessageList(root);
        if (list == null) return null;

        Rect lb = new Rect();
        list.getBoundsInScreen(lb);
        boolean moreAbove = canScroll(list, AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_BACKWARD);
        boolean moreBelow = canScroll(list, AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_FORWARD);

        List<AccessibilityNodeInfo> kids = new ArrayList<>();
        List<Rect> boxes = new ArrayList<>();
        for (int i = 0; i < list.getChildCount(); i++) {
            AccessibilityNodeInfo c = list.getChild(i);
            if (c == null) continue;
            Rect r = new Rect();
            c.getBoundsInScreen(r);
            if (r.height() <= 0) continue;
            boolean touchesTop = r.top <= lb.top;
            boolean touchesBottom = r.bottom >= lb.bottom;
            // A row cut off at the edge can be missing its name/time; it will be
            // read whole after the next scroll. Rows taller than the screen are kept.
            if (!(touchesTop && touchesBottom)) {
                if (touchesTop && moreAbove) continue;
                if (touchesBottom && moreBelow) continue;
            }
            int at = 0;
            while (at < boxes.size() && boxes.get(at).top <= r.top) at++;
            kids.add(at, c);
            boxes.add(at, r);
        }

        List<String> out = new ArrayList<>();
        for (AccessibilityNodeInfo kid : kids) {
            String enc = encodeRow(kid);
            if (enc != null) out.add(enc);
        }
        return out;
    }

    private static String textOf(AccessibilityNodeInfo n) {
        if (n == null) return null;
        CharSequence t = n.getText();
        if (t == null || t.length() == 0) t = n.getContentDescription();
        return t == null ? null : t.toString().trim();
    }

    private static String firstTextById(AccessibilityNodeInfo row, String id) {
        List<AccessibilityNodeInfo> found = row.findAccessibilityNodeInfosByViewId(ID + id);
        if (found == null) return null;
        for (AccessibilityNodeInfo n : found) {
            String t = textOf(n);
            if (t != null && !t.isEmpty()) return t;
        }
        return null;
    }

    /** True for leftover views Discord has hidden by squashing them to zero height. */
    private static boolean isGhost(AccessibilityNodeInfo n) {
        Rect r = new Rect();
        n.getBoundsInScreen(r);
        return r.height() == 0 || r.width() == 0;
    }

    private String encodeRow(AccessibilityNodeInfo row) {
        String author = firstTextById(row, "author_name");
        String time = firstTextById(row, "timestamp");

        String reply = "";
        List<AccessibilityNodeInfo> previews = row.findAccessibilityNodeInfosByViewId(ID + "reply_preview_view");
        if (previews != null) {
            for (AccessibilityNodeInfo p : previews) {
                if (isGhost(p)) continue; // stale preview left over from another message
                String[] r = Render.parseReply(textOf(p));
                if (r != null) reply = r[0] + "\n" + r[1];
            }
        }

        List<AccessibilityNodeInfo> accs = row.findAccessibilityNodeInfosByViewId(ID + "accessories_view");
        AccessibilityNodeInfo bodyNode = (accs != null && !accs.isEmpty()) ? accs.get(0) : null;

        List<String> pieces = new ArrayList<>();
        List<String> reactions = new ArrayList<>();
        collectBody(bodyNode != null ? bodyNode : row, pieces, reactions, 0);
        String body = Render.joinUnique(pieces, "\n");
        String reacts = Render.joinUnique(reactions, ", ");

        if (author != null) return Render.encode("H", author, time, reply, body, reacts);
        if (bodyNode != null) return Render.encode("C", "", "", reply, body, reacts);

        String text = Render.joinUnique(pieces, "\n");
        if (text.isEmpty()) {
            String own = Render.cleanPiece(textOf(row));
            if (own == null) return null;
            text = own;
        }
        if (Render.isDivider(text)) return Render.encode("D", text);
        return Render.encode("O", text);
    }

    private static final String[] SKIP_IDS = {
            "author_avatar", "author_avatar_decoration", "clan_tag_chiplet", "badge", "tag",
            "add_reaction_image", "reaction_emoji", "reaction_count_switcher", "reply_preview_view",
            "header", "author_name", "timestamp"};

    private void collectBody(AccessibilityNodeInfo n, List<String> pieces, List<String> reactions, int depth) {
        if (n == null || depth > 40) return;
        String id = n.getViewIdResourceName();
        if (id != null && id.startsWith(ID)) {
            String shortId = id.substring(ID.length());
            for (String s : SKIP_IDS) if (s.equals(shortId)) return;
        }
        if (depth > 0 && isGhost(n)) return;

        CharSequence desc = n.getContentDescription();
        String reaction = Render.reaction(desc == null ? null : desc.toString());
        if (reaction != null) {
            reactions.add(reaction);
            return;
        }
        if (depth > 0) {
            String t = Render.cleanPiece(n.getText() == null ? null : n.getText().toString());
            if (t != null) pieces.add(t);
            String d = Render.cleanPiece(desc == null ? null : desc.toString());
            if (d != null && (t == null || !t.contains(d))) pieces.add(d);
        }
        for (int i = 0; i < n.getChildCount(); i++) {
            collectBody(n.getChild(i), pieces, reactions, depth + 1);
        }
    }

    /** Name of the open chat, from the toolbar ("HisuiCai (channel)"). */
    private String findChannelName() {
        AccessibilityNodeInfo root = findDiscordRoot();
        if (root == null) return null;
        List<AccessibilityNodeInfo> stack = new ArrayList<>();
        stack.add(root);
        int visited = 0;
        while (!stack.isEmpty() && visited++ < 3000) {
            AccessibilityNodeInfo n = stack.remove(stack.size() - 1);
            if (n == null) continue;
            CharSequence d = n.getContentDescription();
            if (d != null) {
                String s = d.toString();
                int i = s.indexOf(" (channel)");
                if (i > 0 && n.getText() != null) return n.getText().toString().trim();
                if (i > 0 && !s.contains(",")) return s.substring(0, i).trim();
            }
            for (int k = 0; k < n.getChildCount(); k++) stack.add(n.getChild(k));
        }
        return null;
    }

    // ---------------------------------------------------------------- auto-scroll

    private final Runnable autoStep = new Runnable() {
        @Override
        public void run() {
            if (!autoScrolling) return;
            captureNow();
            if (reachedStart) {
                stopAuto("Reached the start of the chat. Tap SAVE.");
                return;
            }
            int size = transcript.size();
            if (size == autoLastSize) autoNoProgress++;
            else autoNoProgress = 0;
            autoLastSize = size;
            if (autoNoProgress >= AUTO_GIVE_UP_AFTER) {
                stopAuto("Auto-scroll stopped: no new messages are loading.");
                return;
            }
            swipeTowardOlder(() -> handler.postDelayed(autoStep, AUTO_SETTLE_MS));
        }
    };

    /**
     * Drags a finger down over the message list (revealing older messages), then
     * holds still briefly before lifting so the list doesn't fling past messages.
     */
    private void swipeTowardOlder(Runnable done) {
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
        float y1 = b.top + b.height() * 0.20f;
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

        final float fx = x, fy2 = y2;
        Path drag = new Path();
        drag.moveTo(x, y1);
        drag.lineTo(x, y2);
        final GestureDescription.StrokeDescription s1 =
                new GestureDescription.StrokeDescription(drag, 0, 300, true);

        final GestureResultCallback finish = new GestureResultCallback() {
            @Override
            public void onCompleted(GestureDescription g) {
                done.run();
            }

            @Override
            public void onCancelled(GestureDescription g) {
                done.run();
            }
        };

        boolean ok = dispatchGesture(new GestureDescription.Builder().addStroke(s1).build(),
                new GestureResultCallback() {
                    @Override
                    public void onCompleted(GestureDescription g) {
                        Path hold = new Path();
                        hold.moveTo(fx, fy2);
                        hold.lineTo(fx, fy2 + 1);
                        GestureDescription.StrokeDescription s2 = s1.continueStroke(hold, 0, 180, false);
                        boolean ok2 = dispatchGesture(
                                new GestureDescription.Builder().addStroke(s2).build(), finish, null);
                        if (!ok2) done.run();
                    }

                    @Override
                    public void onCancelled(GestureDescription g) {
                        done.run();
                    }
                }, null);
        if (!ok) done.run();
    }

    private void startAuto() {
        if (findDiscordRoot() == null) {
            toast("Open a Discord chat first.");
            return;
        }
        setRecording(true);
        autoScrolling = true;
        reachedStart = false;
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
        String who = channelName == null ? "" : channelName.replaceAll("[^\\p{L}\\p{N}]+", "_");
        if (who.length() > 40) who = who.substring(0, 40);
        String name = "discord_" + (who.isEmpty() ? "" : who + "_") + stamp() + ".txt";
        String title = "Discord chat" + (channelName == null ? "" : " with " + channelName)
                + " (captured " + new SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(new Date())
                + ", " + transcript.size() + " rows, oldest first)\n"
                + "========================================";
        try {
            writeDownload(name, Render.render(transcript.snapshotRows(), title));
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
            channelName = null;
            reachedStart = false;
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
