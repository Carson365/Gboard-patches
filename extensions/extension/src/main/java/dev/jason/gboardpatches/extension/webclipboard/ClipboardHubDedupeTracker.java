package dev.jason.gboardpatches.extension.webclipboard;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.regex.Pattern;

/**
 * Suppresses duplicate hub pushes and short "extracted" entity clips (phone/email/url/number)
 * that Gboard derives from a recently synced parent clipboard entry.
 */
final class ClipboardHubDedupeTracker {
    private static final long DEFAULT_WINDOW_MS = 15_000L;
    private static final int DEFAULT_MAX_ENTRIES = 48;
    private static final int MAX_EXTRACT_LENGTH = 64;
    private static final Pattern EMAIL = Pattern.compile(
            "^[A-Z0-9._%+-]+@[A-Z0-9.-]+\\.[A-Z]{2,}$", Pattern.CASE_INSENSITIVE);
    private static final Pattern URL = Pattern.compile(
            "^(https?://|www\\.)\\S+$", Pattern.CASE_INSENSITIVE);

    private final long windowMs;
    private final int maxEntries;
    private final List<RecentText> recent = new ArrayList<>();

    ClipboardHubDedupeTracker() {
        this(DEFAULT_WINDOW_MS, DEFAULT_MAX_ENTRIES);
    }

    ClipboardHubDedupeTracker(long windowMs, int maxEntries) {
        this.windowMs = Math.max(0L, windowMs);
        this.maxEntries = Math.max(1, maxEntries);
    }

    synchronized void remember(String text, long nowMs) {
        String normalized = normalize(text);
        if (normalized.isEmpty()) {
            return;
        }
        long ts = sanitize(nowMs);
        prune(ts);
        removeExact(normalized);
        recent.add(new RecentText(normalized, ts));
        while (recent.size() > maxEntries) {
            recent.remove(0);
        }
    }

    synchronized boolean shouldSuppressPush(String text, long nowMs) {
        String normalized = normalize(text);
        if (normalized.isEmpty()) {
            return false;
        }
        long ts = sanitize(nowMs);
        prune(ts);
        for (RecentText entry : recent) {
            if (entry.text.equals(normalized)) {
                return true;
            }
        }
        if (!looksLikeExtractedEntity(normalized)) {
            return false;
        }
        for (RecentText entry : recent) {
            if (isContiguousExtract(entry.text, normalized)) {
                return true;
            }
        }
        return false;
    }

    synchronized void clear() {
        recent.clear();
    }

    static boolean looksLikeExtractedEntity(String text) {
        String normalized = normalize(text);
        if (normalized.isEmpty() || normalized.length() > MAX_EXTRACT_LENGTH) {
            return false;
        }
        if (EMAIL.matcher(normalized).matches() || URL.matcher(normalized).matches()) {
            return true;
        }
        int digits = 0;
        int letters = 0;
        for (int i = 0; i < normalized.length(); i++) {
            char c = normalized.charAt(i);
            if (c >= '0' && c <= '9') {
                digits++;
            } else if (Character.isLetter(c)) {
                letters++;
            }
        }
        // Phone / OTP / bare number chips: digit-heavy and short.
        if (digits >= 3 && digits >= letters && digits * 2 >= normalized.length()) {
            return true;
        }
        return false;
    }

    static boolean isContiguousExtract(String parent, String extract) {
        String parentText = normalize(parent);
        String extractText = normalize(extract);
        if (parentText.isEmpty() || extractText.isEmpty()) {
            return false;
        }
        if (extractText.length() >= parentText.length()) {
            return false;
        }
        if (extractText.length() > MAX_EXTRACT_LENGTH) {
            return false;
        }
        return parentText.contains(extractText);
    }

    private void prune(long nowMs) {
        Iterator<RecentText> iterator = recent.iterator();
        while (iterator.hasNext()) {
            RecentText entry = iterator.next();
            if (nowMs - entry.atMs > windowMs) {
                iterator.remove();
            }
        }
    }

    private void removeExact(String normalized) {
        Iterator<RecentText> iterator = recent.iterator();
        while (iterator.hasNext()) {
            if (iterator.next().text.equals(normalized)) {
                iterator.remove();
            }
        }
    }

    private static String normalize(String text) {
        return text == null ? "" : text;
    }

    private static long sanitize(long timestampMs) {
        return Math.max(0L, timestampMs);
    }

    private static final class RecentText {
        final String text;
        final long atMs;

        RecentText(String text, long atMs) {
            this.text = text;
            this.atMs = atMs;
        }
    }
}
