package dev.jason.gboardpatches.extension.webclipboard;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public final class ClipboardHubDedupeTrackerTest {
    @Test
    public void suppressesExactRecentDuplicate() {
        ClipboardHubDedupeTracker tracker = new ClipboardHubDedupeTracker(5_000L, 16);
        tracker.remember("hello world 555-1212", 1_000L);
        assertTrue(tracker.shouldSuppressPush("hello world 555-1212", 1_500L));
        assertFalse(tracker.shouldSuppressPush("hello world 555-1212", 7_000L));
    }

    @Test
    public void suppressesExtractedPhoneFromRecentParent() {
        ClipboardHubDedupeTracker tracker = new ClipboardHubDedupeTracker(5_000L, 16);
        tracker.remember("Call me at 555-1212 tonight", 1_000L);
        assertTrue(ClipboardHubDedupeTracker.looksLikeExtractedEntity("555-1212"));
        assertTrue(tracker.shouldSuppressPush("555-1212", 1_200L));
        assertFalse(tracker.shouldSuppressPush("999-0000", 1_200L));
    }

    @Test
    public void doesNotTreatLongUniqueTextAsExtract() {
        ClipboardHubDedupeTracker tracker = new ClipboardHubDedupeTracker(5_000L, 16);
        tracker.remember("parent note without matching child", 1_000L);
        assertFalse(tracker.shouldSuppressPush(
                "completely different clipboard payload", 1_200L));
    }

    @Test
    public void isContiguousExtractRequiresStrictSubstring() {
        assertTrue(ClipboardHubDedupeTracker.isContiguousExtract(
                "price is 42 dollars", "42"));
        assertFalse(ClipboardHubDedupeTracker.isContiguousExtract("42", "42"));
        assertFalse(ClipboardHubDedupeTracker.isContiguousExtract("abc", "abcd"));
    }
}
