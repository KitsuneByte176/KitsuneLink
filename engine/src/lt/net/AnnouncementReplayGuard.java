package lt.net;

import java.util.*;

/**
 * Bounded in-memory replay protection for verified signed rendezvous envelopes.
 * Call only after signature/pin/expiry validation. Entries naturally expire;
 * restart clears the cache, while the signed expiry still limits replay value.
 */
public final class AnnouncementReplayGuard {
    private static final int MAX_ENTRIES = 4096;
    private final LinkedHashMap<String, Long> seen = new LinkedHashMap<>();

    public synchronized boolean accept(SignedPeerAnnouncement announcement, long nowEpochMillis) {
        Objects.requireNonNull(announcement, "announcement");
        seen.entrySet().removeIf(entry -> entry.getValue() <= nowEpochMillis);
        String key = announcement.deviceId() + ":" + Base64.getEncoder().encodeToString(announcement.nonce());
        if (seen.containsKey(key)) return false;
        while (seen.size() >= MAX_ENTRIES) {
            Iterator<String> iterator = seen.keySet().iterator();
            if (!iterator.hasNext()) break;
            iterator.next(); iterator.remove();
        }
        seen.put(key, announcement.expiresAtEpochMillis());
        return true;
    }

    public synchronized int size() { return seen.size(); }
}
