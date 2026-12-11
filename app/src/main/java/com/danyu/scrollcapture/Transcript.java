package com.danyu.scrollcapture;

import java.util.ArrayList;
import java.util.List;

/**
 * Stitches together the overlapping "snapshots" of on-screen messages that we
 * see while the user scrolls, into one ordered transcript (oldest at top).
 *
 * Each snapshot is the list of message rows currently visible, top to bottom.
 * Consecutive snapshots overlap, so we find the alignment (offset) at which the
 * snapshot best matches what we already have, then add whatever sticks out
 * above (older messages) or below (newer messages).
 *
 * Pure Java, no Android dependencies, so it can be unit tested on a PC.
 */
public class Transcript {

    public static final String GAP_MARKER = "··· (possible gap: scrolled too fast) ···";

    private final List<String> rows = new ArrayList<>();
    private int lastOffset = 0;

    public synchronized int size() {
        return rows.size();
    }

    public synchronized void clear() {
        rows.clear();
        lastOffset = 0;
    }

    public synchronized List<String> snapshotRows() {
        return new ArrayList<>(rows);
    }

    /**
     * Merges one on-screen snapshot.
     *
     * @return number of new rows added
     */
    public synchronized int merge(List<String> snap) {
        if (snap == null || snap.isEmpty()) return 0;
        int n = rows.size();
        int m = snap.size();

        if (n == 0) {
            rows.addAll(snap);
            lastOffset = 0;
            return m;
        }

        // Find the offset k (snap[j] lines up with rows[k + j]) with the best match
        // score. Matches are weighted by length, so long distinctive rows count far
        // more than short repeated ones like "lol".
        int bestK = Integer.MIN_VALUE;
        long bestMatches = 0;
        for (int k = -(m - 1); k <= n - 1; k++) {
            long matches = 0;
            int jStart = Math.max(0, -k);
            int jEnd = Math.min(m, n - k);
            for (int j = jStart; j < jEnd; j++) {
                String sj = snap.get(j);
                if (rows.get(k + j).equals(sj)) matches += 1 + sj.length();
            }
            if (matches > bestMatches
                    || (matches == bestMatches && matches > 0
                        && Math.abs(k - lastOffset) < Math.abs(bestK - lastOffset))) {
                bestMatches = matches;
                bestK = k;
            }
        }

        if (bestMatches == 0) {
            // No overlap at all: the user jumped/flung faster than we could read.
            // Guess the direction from where we were last looking.
            boolean nearTop = lastOffset <= n / 2;
            if (nearTop) {
                List<String> add = new ArrayList<>(snap);
                add.add(GAP_MARKER);
                rows.addAll(0, add);
                lastOffset = 0;
            } else {
                rows.add(GAP_MARKER);
                lastOffset = rows.size();
                rows.addAll(snap);
            }
            return m;
        }

        int added = 0;

        // Rows that stick out below the end of what we have (newer messages).
        for (int j = 0; j < m; j++) {
            int pos = bestK + j;
            if (pos >= n) {
                rows.add(snap.get(j));
                added++;
            } else if (pos >= 0) {
                // Overlapping row that differs: keep the more complete version
                // (e.g. a row that was cut off at the screen edge last time).
                String have = rows.get(pos);
                String now = snap.get(j);
                if (!have.equals(now) && now.length() > have.length() && now.contains(have)) {
                    rows.set(pos, now);
                }
            }
        }

        // Rows that stick out above the start (older messages): insert at top.
        if (bestK < 0) {
            int above = -bestK;
            rows.addAll(0, snap.subList(0, above));
            added += above;
            lastOffset = 0;
        } else {
            lastOffset = bestK;
        }
        return added;
    }

    public synchronized String toText() {
        StringBuilder sb = new StringBuilder();
        for (String r : rows) {
            sb.append(r).append("\n\n");
        }
        return sb.toString();
    }
}
