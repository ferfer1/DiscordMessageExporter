package com.danyu.scrollcapture;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Turns the encoded rows captured from Discord's chat list into a readable
 * plain-text log. Pure Java (no Android), so it can be unit tested on a PC.
 *
 * Encoded row = fields joined by {@link #SEP}:
 *   H, author, timestamp, reply, body, reactions   (message with a name/time header)
 *   C, "",     "",        reply, body, reactions   (grouped follow-up message, same author)
 *   D, date text                                    (date divider, e.g. "December 10, 2026")
 *   O, text                                         (anything else)
 */
public final class Render {

    public static final String SEP = "\u001F";

    private Render() {
    }

    public static String encode(String type, String... fields) {
        StringBuilder sb = new StringBuilder(type);
        for (String f : fields) sb.append(SEP).append(f == null ? "" : f);
        return sb.toString();
    }

    // ------------------------------------------------------------ piece cleanup

    private static final Pattern REACTION = Pattern.compile(
            "^(.*), ([\\d,]+) reactions?, press to (?:react|remove your reaction)$");

    /** Returns "name count" if the description is a reaction chip, else null. */
    public static String reaction(String desc) {
        if (desc == null) return null;
        Matcher m = REACTION.matcher(desc.trim());
        if (!m.matches()) return null;
        String name = m.group(1).trim();
        if (name.isEmpty()) name = "?";
        return name + " " + m.group(2);
    }

    /** Cleans one piece of text from the screen; returns null if it's UI noise. */
    public static String cleanPiece(String s) {
        if (s == null) return null;
        s = s.replace("​", "").replace("￼", "").trim();
        if (s.isEmpty()) return null;
        switch (s) {
            case "Add Reaction":
            case "Play Full Video":
            case "Jump To Present":
            case "•":
                return null;
            case "spoiler, hidden":
                return "[spoiler]";
        }
        String enlarge = ", button, double tap to enlarge";
        if (s.endsWith(enlarge)) {
            String p = s.substring(0, s.length() - enlarge.length()).trim();
            if (p.equals("image")) return "[image]";
            if (p.equals("GIF")) return "[GIF]";
            if (p.endsWith(", GIF")) return "[GIF: " + p.substring(0, p.length() - 5) + "]";
            return "[" + p + "]";
        }
        if (s.startsWith("video, button")) return "[video]";
        if (s.startsWith("Sticker, ")) return "[sticker: " + s.substring(9) + "]";
        return s;
    }

    /** "Reply message preview, Name, text" -> {"Name", "text"}. */
    public static String[] parseReply(String desc) {
        if (desc == null) return null;
        String s = desc.replace("​", "").replace("￼", "").trim();
        String prefix = "Reply message preview, ";
        if (s.startsWith(prefix)) s = s.substring(prefix.length());
        int comma = s.indexOf(", ");
        String who = comma < 0 ? s : s.substring(0, comma);
        String text = comma < 0 ? "" : s.substring(comma + 2).trim().replaceAll("\\s+", " ");
        if (text.equals("Tap to see attachment")) text = "[attachment]";
        return new String[]{who.trim(), text};
    }

    // ------------------------------------------------------------ dates and times

    private static final String[] MONTHS = {"January", "February", "March", "April", "May", "June",
            "July", "August", "September", "October", "November", "December"};

    private static final Pattern DIVIDER = Pattern.compile(
            "^(January|February|March|April|May|June|July|August|September|October|November|December) (\\d{1,2}), (\\d{4})$");
    private static final Pattern FULL = Pattern.compile("^(\\d{1,2})/(\\d{1,2})/(\\d{4}) (.+)$");
    private static final Pattern YESTERDAY = Pattern.compile("^Yesterday at (.+)$");
    private static final Pattern TODAY = Pattern.compile("^(?:Today at )?(\\d{1,2}:\\d{2}\\s?[AP]M)$");

    public static boolean isDivider(String s) {
        return s != null && DIVIDER.matcher(s.trim()).matches();
    }

    /** "December 10, 2026" -> "2026-12-10". */
    public static String dividerToIso(String s) {
        Matcher m = DIVIDER.matcher(s.trim());
        if (!m.matches()) return null;
        int month = 0;
        for (int i = 0; i < 12; i++) if (MONTHS[i].equals(m.group(1))) month = i + 1;
        return String.format("%s-%02d-%02d", m.group(3), month, Integer.parseInt(m.group(2)));
    }

    /**
     * Normalises Discord's timestamp text. "Yesterday at"/"Today" times take the
     * date of the most recent date divider, which is the real day of the message.
     */
    public static String normalizeTime(String ts, String dividerIso) {
        if (ts == null || ts.isEmpty()) return "";
        ts = ts.trim();
        Matcher m = FULL.matcher(ts);
        if (m.matches()) {
            return String.format("%s-%02d-%02d %s", m.group(3),
                    Integer.parseInt(m.group(1)), Integer.parseInt(m.group(2)), m.group(4));
        }
        m = YESTERDAY.matcher(ts);
        if (m.matches()) return (dividerIso != null ? dividerIso : "Yesterday") + " " + m.group(1);
        m = TODAY.matcher(ts);
        if (m.matches()) return (dividerIso != null ? dividerIso : "Today") + " " + m.group(1);
        return ts;
    }

    // ------------------------------------------------------------ rendering

    public static String render(List<String> rows, String title) {
        StringBuilder sb = new StringBuilder();
        if (title != null && !title.isEmpty()) sb.append(title).append("\n\n");

        String dividerIso = null;
        String author = null;
        String time = "";

        for (String row : rows) {
            if (row.equals(Transcript.GAP_MARKER)) {
                sb.append("\n").append(row).append("\n\n");
                continue;
            }
            String[] f = row.split(SEP, -1);
            String type = f[0];
            if (type.equals("D")) {
                dividerIso = dividerToIso(f[1]);
                sb.append("\n===== ").append(f[1]).append(" =====\n\n");
                continue;
            }
            if (type.equals("O")) {
                sb.append(f.length > 1 ? f[1].replace("\n", " · ") : "").append("\n\n");
                continue;
            }
            if (f.length < 6) {
                sb.append(String.join(" ", f)).append('\n');
                continue;
            }
            if (type.equals("H")) {
                author = f[1];
                time = normalizeTime(f[2], dividerIso);
            }
            String who = author == null ? "?" : author;
            String reply = f[3];
            String body = f[4];
            String reacts = f[5];

            StringBuilder line = new StringBuilder();
            line.append('[').append(time.isEmpty() ? "?" : time).append("] ").append(who);
            if (!reply.isEmpty()) {
                String[] r = reply.split("\n", 2);
                line.append(" (replying to ").append(r[0]);
                if (r.length > 1 && !r[1].isEmpty()) line.append(": \"").append(shorten(r[1], 80)).append('"');
                line.append(')');
            }
            line.append(": ");
            String[] bodyLines = body.isEmpty() ? new String[]{""} : body.split("\n", -1);
            line.append(bodyLines[0]);
            for (int i = 1; i < bodyLines.length; i++) line.append("\n    ").append(bodyLines[i]);
            if (!reacts.isEmpty()) line.append("\n    (reactions: ").append(reacts).append(')');
            sb.append(line).append('\n');
        }
        return sb.toString();
    }

    private static String shorten(String s, int max) {
        return s.length() <= max ? s : s.substring(0, max - 1) + "…";
    }

    /** Joins non-empty pieces, dropping exact repeats. */
    public static String joinUnique(List<String> pieces, String sep) {
        List<String> out = new ArrayList<>();
        for (String p : pieces) if (p != null && !p.isEmpty() && !out.contains(p)) out.add(p);
        return String.join(sep, out);
    }
}
