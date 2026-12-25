package lt;

import java.io.IOException;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.nio.channels.Channels;
import java.nio.ByteBuffer;
import java.nio.channels.SeekableByteChannel;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.SecureRandom;
import java.security.*;
import java.security.spec.*;
import java.util.Base64;
import java.util.*;

/** Persistent settings (config.json in the engine's home folder). Thread-safe. */
public final class Config {
    // No I, L, O, 0 or 1 so codes are easy to read out and type.
    public static final String ALPHABET = "ABCDEFGHJKMNPQRSTUVWXYZ23456789";
    public static final int CODE_LENGTH = 10;
    private static final SecureRandom RNG = new SecureRandom();

    public final Path home;
    private final Path file;
    private Map<String, Object> d = new LinkedHashMap<>();
    private KeyPair deviceKeyPair;
    private Map<String, Object> lastPersisted = new LinkedHashMap<>();
    private final ConfigWriter configWriter;

    @FunctionalInterface
    interface ConfigWriter { void write(Path temporary, Path target, String json) throws IOException; }

    private static final ConfigWriter DEFAULT_CONFIG_WRITER = (temporary, target, json) -> {
        Files.writeString(temporary, json, StandardCharsets.UTF_8, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING);
        try { Files.setPosixFilePermissions(temporary, PosixFilePermissions.fromString("rw-------")); }
        catch (UnsupportedOperationException ignored) { }
        try { Files.move(temporary, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE); }
        catch (AtomicMoveNotSupportedException unsupported) { Files.move(temporary, target, StandardCopyOption.REPLACE_EXISTING); }
    };

    public Config(Path home) throws IOException { this(home, DEFAULT_CONFIG_WRITER); }

    Config(Path home, ConfigWriter configWriter) throws IOException {
        this.home = home;
        this.configWriter = Objects.requireNonNull(configWriter);
        Files.createDirectories(home);
        this.file = home.resolve("config.json");
        load();
        this.lastPersisted = copyData(d);
        loadOrCreateDeviceKey();
        restrictSensitiveFilePermissions(file);
        restrictSensitiveFilePermissions(home.resolve("security.log"));
    }

    // ---------- codes & names ----------

    public static String newCode() {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < CODE_LENGTH; i++) sb.append(ALPHABET.charAt(RNG.nextInt(ALPHABET.length())));
        return sb.toString();
    }

    public static String normalizeCode(String s) {
        if (s == null) return "";
        StringBuilder sb = new StringBuilder();
        for (char c : s.toCharArray()) if (Character.isLetterOrDigit(c)) sb.append(Character.toUpperCase(c));
        return sb.toString();
    }

    public static String formatCode(String c) {
        return c.length() == CODE_LENGTH ? c.substring(0, 5) + "-" + c.substring(5) : c;
    }

    /** Names come from the network or the user: strip control characters and limit the length. */
    public static String cleanName(String s, String fallback) {
        if (s == null) return fallback;
        StringBuilder sb = new StringBuilder();
        for (char c : s.toCharArray()) if (c >= 0x20 && c != 0x7f) sb.append(c);
        String t = sb.toString().trim();
        if (t.length() > 64) t = t.substring(0, 64);
        return t.isEmpty() ? fallback : t;
    }

    // ---------- load / save ----------

    private void load() throws IOException {
        if (Files.isSymbolicLink(file)) throw new IOException("Refusing to read config.json through a symbolic link");
        if (Files.exists(file, LinkOption.NOFOLLOW_LINKS)) {
            try (SeekableByteChannel channel = Files.newByteChannel(file, Set.of(StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS))) {
                d = Json.parseObject(new String(Channels.newInputStream(channel).readAllBytes(), StandardCharsets.UTF_8));
            } catch (Exception e) {
                // Preserve the original before defaults are written. If the backup fails,
                // abort startup rather than silently destroying the user's settings.
                String stamp = java.time.format.DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss-SSS")
                        .withZone(java.time.ZoneId.systemDefault()).format(java.time.Instant.now());
                Path backup = file.resolveSibling("config.json.corrupt-" + stamp + ".bak");
                Files.copy(file, backup, StandardCopyOption.COPY_ATTRIBUTES);
                Engine.log("config.json was unreadable; preserved original as " + backup.getFileName() + ": " + e);
                d = new LinkedHashMap<>();
            }
        }
        boolean changed = false;
        if (!(d.get("deviceId") instanceof String)) { d.put("deviceId", UUID.randomUUID().toString()); changed = true; }
        if (!(d.get("deviceName") instanceof String)) { d.put("deviceName", defaultName()); changed = true; }
        if (!(d.get("code") instanceof String c) || c.length() != CODE_LENGTH) { d.put("code", newCode()); changed = true; }
        if (!(d.get("encryption") instanceof Boolean)) { d.put("encryption", true); changed = true; }
        if (!(d.get("autoAccept") instanceof Boolean)) { d.put("autoAccept", false); changed = true; }
        if (!(d.get("notifications") instanceof Boolean)) { d.put("notifications", true); changed = true; }
        if (!(d.get("speedLimitKB") instanceof Number)) { d.put("speedLimitKB", 0L); changed = true; }
        if (!(d.get("maxConcurrent") instanceof Number)) { d.put("maxConcurrent", 2L); changed = true; }
        if (!(d.get("downloadDir") instanceof String)) {
            d.put("downloadDir", Paths.get(System.getProperty("user.home"), "Downloads", "KitsuneLink").toString());
            changed = true;
        }
        if (!(d.get("receiveOrganization") instanceof String mode)
                || !Set.of("sender", "type", "flat").contains(mode)) {
            d.put("receiveOrganization", "sender");
            changed = true;
        }
        if (!(d.get("bandwidthScheduleEnabled") instanceof Boolean)) { d.put("bandwidthScheduleEnabled", false); changed = true; }
        if (!(d.get("bandwidthScheduleStart") instanceof String)) { d.put("bandwidthScheduleStart", "22:00"); changed = true; }
        if (!(d.get("bandwidthScheduleEnd") instanceof String)) { d.put("bandwidthScheduleEnd", "07:00"); changed = true; }
        if (!(d.get("bandwidthScheduleLimitKB") instanceof Number)) { d.put("bandwidthScheduleLimitKB", 512L); changed = true; }
        try {
            java.time.LocalTime start = java.time.LocalTime.parse(String.valueOf(d.get("bandwidthScheduleStart")));
            java.time.LocalTime end = java.time.LocalTime.parse(String.valueOf(d.get("bandwidthScheduleEnd")));
            if (start.equals(end)) throw new java.time.DateTimeException("empty schedule");
        } catch (RuntimeException invalidSchedule) {
            d.put("bandwidthScheduleStart", "22:00");
            d.put("bandwidthScheduleEnd", "07:00");
            d.put("bandwidthScheduleEnabled", false);
            changed = true;
        }
        long scheduledLimit = ((Number) d.get("bandwidthScheduleLimitKB")).longValue();
        long safeScheduledLimit = Math.max(1L, Math.min(10_000_000L, scheduledLimit));
        if (scheduledLimit != safeScheduledLimit) { d.put("bandwidthScheduleLimitKB", safeScheduledLimit); changed = true; }
        if (!(d.get("shares") instanceof List)) { d.put("shares", new ArrayList<>()); changed = true; }
        if (!(d.get("peers") instanceof Map)) { d.put("peers", new LinkedHashMap<String, Object>()); changed = true; }
        if (!(d.get("blockedPeers") instanceof List)) { d.put("blockedPeers", new ArrayList<String>()); changed = true; }
        if (changed) save();
    }

    private void loadOrCreateDeviceKey() throws IOException {
        try {
            String pub = (String) d.get("identityPublicKey");
            String legacyPrivate = (String) d.get("identityPrivateKey");
            NativeCredentialStore nativeStore = new NativeCredentialStore(home, String.valueOf(d.get("deviceId")));
            byte[] privateBytes = null;
            boolean nativeAvailable = nativeStore.supported();
            boolean migratedToNative = false;

            if (nativeAvailable) {
                try {
                    privateBytes = nativeStore.read();
                } catch (IOException storeUnavailable) {
                    // A missing DBus/keychain service on a fresh install must not brick startup.
                    // An established identity without a legacy copy still fails closed below.
                    if (pub != null && legacyPrivate == null) {
                        throw new IOException("Cannot access the native credential store for the existing device identity; refusing to rotate identity", storeUnavailable);
                    }
                    Engine.log("Native credential store unavailable; using the protected legacy configuration fallback: " + storeUnavailable.getMessage());
                    nativeAvailable = false;
                }
            }

            if (nativeAvailable && privateBytes == null && legacyPrivate != null) {
                // Migrate only after the native store confirms it can persist the key.
                privateBytes = Base64.getDecoder().decode(legacyPrivate);
                try {
                    nativeStore.write(privateBytes);
                    migratedToNative = true;
                } catch (IOException storeUnavailable) {
                    nativeAvailable = false;
                    Engine.log("Native credential migration unavailable; retaining the legacy identity key: " + storeUnavailable.getMessage());
                }
            }

            if (!nativeAvailable && legacyPrivate != null) {
                privateBytes = Base64.getDecoder().decode(legacyPrivate);
            }

            if (privateBytes != null && pub != null) {
                KeyFactory kf = KeyFactory.getInstance("Ed25519");
                PrivateKey privateKey = kf.generatePrivate(new PKCS8EncodedKeySpec(privateBytes));
                PublicKey publicKey = kf.generatePublic(new X509EncodedKeySpec(Base64.getDecoder().decode(pub)));
                deviceKeyPair = new KeyPair(publicKey, privateKey);
                if (!keyPairMatches(deviceKeyPair))
                    throw new IOException("Stored device identity public and private keys do not match; refusing to start with an invalid identity");
                if (nativeAvailable && legacyPrivate != null) {
                    d.remove("identityPrivateKey");
                    save();
                }
                if (migratedToNative)
                    securityEvent("identity_key_migrated", "", "Migrated device identity into the operating-system credential store");
                return;
            }

            if (pub != null) {
                throw new IOException("Device identity private key is missing from its configured credential store; refusing to rotate identity automatically");
            }

            KeyPairGenerator generator = KeyPairGenerator.getInstance("Ed25519");
            deviceKeyPair = generator.generateKeyPair();
            d.put("identityPublicKey", Base64.getEncoder().encodeToString(deviceKeyPair.getPublic().getEncoded()));
            if (nativeAvailable) {
                try {
                    nativeStore.write(deviceKeyPair.getPrivate().getEncoded());
                    d.remove("identityPrivateKey");
                } catch (IOException storeUnavailable) {
                    // New identities may safely use the documented owner-only fallback. Existing
                    // identities never take this path because their public key triggers fail-closed.
                    Engine.log("Native credential store unavailable for new identity; using configuration fallback: " + storeUnavailable.getMessage());
                    d.put("identityPrivateKey", Base64.getEncoder().encodeToString(deviceKeyPair.getPrivate().getEncoded()));
                }
            } else {
                d.put("identityPrivateKey", Base64.getEncoder().encodeToString(deviceKeyPair.getPrivate().getEncoded()));
            }
            save();
            try { Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-------")); }
            catch (UnsupportedOperationException ignored) { }
        } catch (GeneralSecurityException | IllegalArgumentException e) {
            throw new IOException("Cannot load or create device identity key", e);
        }
    }

    private static boolean keyPairMatches(KeyPair pair) throws IOException {
        try {
            byte[] challenge = new byte[32];
            RNG.nextBytes(challenge);
            Signature signer = Signature.getInstance("Ed25519");
            signer.initSign(pair.getPrivate());
            signer.update(challenge);
            byte[] signed = signer.sign();
            Signature verifier = Signature.getInstance("Ed25519");
            verifier.initVerify(pair.getPublic());
            verifier.update(challenge);
            return verifier.verify(signed);
        } catch (GeneralSecurityException e) {
            throw new IOException("Cannot validate stored device identity keypair", e);
        }
    }

    /** Re-apply restrictive permissions on every startup, including upgraded installations. */
    private static void restrictSensitiveFilePermissions(Path path) {
        try {
            if (Files.exists(path, LinkOption.NOFOLLOW_LINKS) && !Files.isSymbolicLink(path))
                Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rw-------"));
        } catch (UnsupportedOperationException | IOException ignored) {
            // Non-POSIX platforms need their native credential-store/ACL integration.
        }
    }

    public synchronized KeyPair deviceKeyPair() { return deviceKeyPair; }

    /** Pins the first authenticated key; a later key change is rejected. */
    public synchronized boolean pinPeerKey(String id, byte[] encodedKey) {
        Map<String, Object> peer = peerEntry(id);
        String incoming = Base64.getEncoder().encodeToString(encodedKey);
        Object existing = peer.get("identityPublicKey");
        if (existing instanceof String pinned) {
            boolean matches = MessageDigest.isEqual(
                    pinned.getBytes(StandardCharsets.US_ASCII), incoming.getBytes(StandardCharsets.US_ASCII));
            if (!matches) securityEvent("identity_key_changed", id, "Rejected an unexpected device identity key");
            return matches;
        }
        peer.put("identityPublicKey", incoming);
        peer.put("identityFingerprint", fingerprint(encodedKey));
        save();
        securityEvent("identity_pinned", id, "Pinned device identity after authenticated pairing");
        return true;
    }

    public synchronized void securityEvent(String event, String peerId, String detail) {
        try {
            Path log = home.resolve("security.log");
            if (Files.isSymbolicLink(log)) throw new IOException("Refusing to append to security.log through a symbolic link");
            String line = Json.write(Json.map("time", java.time.Instant.now().toString(),
                    "event", cleanName(event, "security_event"), "peerId", cleanName(peerId, ""),
                    "detail", cleanName(detail, ""))) + System.lineSeparator();
            try (SeekableByteChannel channel = Files.newByteChannel(log,
                    Set.of(StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.APPEND, LinkOption.NOFOLLOW_LINKS))) {
                ByteBuffer bytes = StandardCharsets.UTF_8.encode(line);
                while (bytes.hasRemaining()) channel.write(bytes);
            }
            try { Files.setPosixFilePermissions(log, PosixFilePermissions.fromString("rw-------")); }
            catch (UnsupportedOperationException ignored) { }
        } catch (IOException e) { Engine.log("Could not write security audit event: " + e); }
    }

    public synchronized String peerFingerprint(String id) {
        Object value = peersMap().get(id);
        return value instanceof Map<?, ?> map ? String.valueOf(map.containsKey("identityFingerprint") ? map.get("identityFingerprint") : "") : "";
    }

    public synchronized boolean peerFingerprintVerified(String id) {
        Object value = peersMap().get(id);
        return value instanceof Map<?, ?> map && Boolean.TRUE.equals(map.get("identityFingerprintVerified"));
    }

    /** Mark a fingerprint verified only after the owner supplies an independently compared value. */
    public synchronized boolean verifyPeerFingerprint(String id, String expected) {
        String actual = peerFingerprint(id);
        String normalized = expected == null ? "" : expected.replaceAll("[^0-9a-fA-F]", "").toLowerCase(Locale.ROOT);
        String actualNormalized = actual.replaceAll("[^0-9a-fA-F]", "").toLowerCase(Locale.ROOT);
        if (actualNormalized.isEmpty() || !MessageDigest.isEqual(
                actualNormalized.getBytes(StandardCharsets.US_ASCII), normalized.getBytes(StandardCharsets.US_ASCII))) {
            securityEvent("fingerprint_verification_failed", id, "User-supplied fingerprint did not match the pinned identity");
            return false;
        }
        Map<String, Object> peer = peerEntry(id);
        peer.put("identityFingerprintVerified", true);
        peer.put("identityFingerprintVerifiedAt", java.time.Instant.now().toString());
        save();
        securityEvent("fingerprint_verified", id, "Pinned device fingerprint independently verified by owner");
        return true;
    }

    public static String fingerprint(byte[] encodedKey) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(encodedKey);
            return HexFormat.ofDelimiter(":").formatHex(digest).toUpperCase(Locale.ROOT);
        } catch (GeneralSecurityException e) { throw new IllegalStateException(e); }
    }

    private static String defaultName() {
        String n = System.getenv("COMPUTERNAME");
        if (n == null || n.isBlank()) n = System.getenv("HOSTNAME");
        if (n == null || n.isBlank()) {
            try { n = InetAddress.getLocalHost().getHostName(); } catch (Exception e) { n = null; }
        }
        return cleanName(n, "My PC");
    }

    private static Map<String, Object> copyData(Map<String, Object> source) {
        return Json.parseObject(Json.write(source));
    }

    private synchronized void save() {
        Path tmp = null;
        try {
            // A unique owner-only temp file avoids following a pre-planted config.json.tmp symlink.
            tmp = Files.createTempFile(home, ".config-", ".tmp");
            configWriter.write(tmp, file, Json.write(d));
            lastPersisted = copyData(d);
        } catch (IOException e) {
            d = copyData(lastPersisted);
            Engine.log("Could not save config; in-memory settings were rolled back: " + e);
            throw new IllegalStateException("Could not persist KitsuneLink settings; previous settings were retained", e);
        } finally {
            if (tmp != null) try { Files.deleteIfExists(tmp); } catch (IOException ignored) { }
        }
    }

    // ---------- this device ----------

    public synchronized String deviceId() { return (String) d.get("deviceId"); }
    public synchronized String deviceName() { return (String) d.get("deviceName"); }
    public synchronized void setDeviceName(String n) { d.put("deviceName", cleanName(n, deviceName())); save(); }
    public synchronized String code() { return (String) d.get("code"); }
    public synchronized String generateOneTimeCode() {
        String value;
        do { value = newCode(); } while (value.equals(code()));
        d.put("oneTimeCode", value);
        d.put("oneTimeCodeExpiresAt", System.currentTimeMillis() + 5 * 60_000L);
        d.remove("oneTimeCodeReservedBy");
        save();
        securityEvent("one_time_pairing_code_created", "", "Created a single-use pairing code valid for five minutes");
        return value;
    }
    public synchronized String oneTimeCode() {
        Object raw = d.get("oneTimeCode"), expiry = d.get("oneTimeCodeExpiresAt");
        if (!(raw instanceof String value) || !(expiry instanceof Number n) || n.longValue() <= System.currentTimeMillis()) return null;
        return value;
    }
    public synchronized long oneTimeCodeExpiresAt() {
        return oneTimeCode() == null ? 0L : ((Number) d.get("oneTimeCodeExpiresAt")).longValue();
    }
    public synchronized String oneTimeCodeReservedBy() {
        Object value = d.get("oneTimeCodeReservedBy");
        return value instanceof String id && !id.isBlank() ? id : null;
    }
    public synchronized boolean reserveOneTimeCode(String expected, String peerId) {
        String active = oneTimeCode();
        if (active == null || expected == null || peerId == null || peerId.isBlank()
                || !MessageDigest.isEqual(active.getBytes(StandardCharsets.US_ASCII), expected.getBytes(StandardCharsets.US_ASCII))) return false;
        String reserved = oneTimeCodeReservedBy();
        if (reserved != null) return reserved.equals(peerId);
        d.put("oneTimeCodeReservedBy", peerId);
        save();
        securityEvent("one_time_pairing_code_reserved", peerId, "Reserved a temporary pairing code for this device identity");
        return true;
    }
    public synchronized boolean consumeOneTimeCode(String expected, String peerId) {
        String active = oneTimeCode();
        if (active == null || expected == null || !MessageDigest.isEqual(
                active.getBytes(StandardCharsets.US_ASCII), expected.getBytes(StandardCharsets.US_ASCII))) return false;
        if (peerId != null && !peerId.equals(oneTimeCodeReservedBy())) return false;
        d.remove("oneTimeCode");
        d.remove("oneTimeCodeExpiresAt");
        d.remove("oneTimeCodeReservedBy");
        save();
        securityEvent("one_time_pairing_code_consumed", peerId == null ? "" : peerId,
                "Single-use pairing code was consumed after authenticated pairing confirmation");
        return true;
    }
    public synchronized String regenerateCode() {
        d.put("code", newCode()); save();
        securityEvent("pairing_code_regenerated", "", "Local device pairing code was rotated");
        return code();
    }
    public synchronized boolean encryption() { return (Boolean) d.get("encryption"); }
    public synchronized void setEncryption(boolean b) { d.put("encryption", b); save(); }
    public synchronized boolean autoAccept() { return (Boolean) d.get("autoAccept"); }
    public synchronized void setAutoAccept(boolean b) { d.put("autoAccept", b); save(); }
    /** Speed limit in KB/s for what this PC sends and downloads; 0 = unlimited. */
    public synchronized long speedLimitKB() { return ((Number) d.get("speedLimitKB")).longValue(); }
    public synchronized void setSpeedLimitKB(long kb) { d.put("speedLimitKB", Math.max(0, Math.min(kb, 10_000_000L))); save(); }
    public synchronized boolean bandwidthScheduleEnabled() { return Boolean.TRUE.equals(d.get("bandwidthScheduleEnabled")); }
    public synchronized String bandwidthScheduleStart() { return String.valueOf(d.getOrDefault("bandwidthScheduleStart", "22:00")); }
    public synchronized String bandwidthScheduleEnd() { return String.valueOf(d.getOrDefault("bandwidthScheduleEnd", "07:00")); }
    public synchronized long bandwidthScheduleLimitKB() { return Math.max(1L, Math.min(10_000_000L, ((Number) d.getOrDefault("bandwidthScheduleLimitKB", 512L)).longValue())); }
    public synchronized void setBandwidthSchedule(boolean enabled, String start, String end, long limitKB) {
        java.time.LocalTime a = java.time.LocalTime.parse(start), b = java.time.LocalTime.parse(end);
        if (a.equals(b)) throw new IllegalArgumentException("Schedule start and end must be different");
        if (limitKB < 1 || limitKB > 10_000_000L) throw new IllegalArgumentException("Scheduled speed limit must be between 1 and 10000000 KB/s");
        d.put("bandwidthScheduleEnabled", enabled); d.put("bandwidthScheduleStart", a.toString());
        d.put("bandwidthScheduleEnd", b.toString()); d.put("bandwidthScheduleLimitKB", limitKB); save();
    }
    static boolean isWithinDailyWindow(java.time.LocalTime now, java.time.LocalTime start, java.time.LocalTime end) {
        if (start.equals(end)) return false;
        return start.isBefore(end) ? !now.isBefore(start) && now.isBefore(end)
                : !now.isBefore(start) || now.isBefore(end);
    }
    public synchronized long effectiveSpeedLimitKB() {
        if (bandwidthScheduleEnabled()) {
            java.time.LocalTime now = java.time.LocalTime.now();
            if (isWithinDailyWindow(now, java.time.LocalTime.parse(bandwidthScheduleStart()), java.time.LocalTime.parse(bandwidthScheduleEnd())))
                return bandwidthScheduleLimitKB();
        }
        return speedLimitKB();
    }
    /** How many sends run at the same time (1-8); the rest wait in the queue. */
    public synchronized int maxConcurrent() { return (int) Math.max(1, Math.min(8, ((Number) d.get("maxConcurrent")).longValue())); }
    public synchronized void setMaxConcurrent(int n) { d.put("maxConcurrent", (long) Math.max(1, Math.min(8, n))); save(); }
    public synchronized boolean notifications() { return (Boolean) d.get("notifications"); }
    public synchronized void setNotifications(boolean b) { d.put("notifications", b); save(); }
    public synchronized Path downloadDir() { return Paths.get((String) d.get("downloadDir")); }
    public synchronized void setDownloadDir(Path p) { d.put("downloadDir", p.toAbsolutePath().toString()); save(); }
    /** Incoming-file organization: sender (legacy default), type, or flat. */
    public synchronized String receiveOrganization() {
        Object value = d.get("receiveOrganization");
        return value instanceof String mode && Set.of("sender", "type", "flat").contains(mode) ? mode : "sender";
    }
    public synchronized void setReceiveOrganization(String mode) {
        if (!Set.of("sender", "type", "flat").contains(mode))
            throw new IllegalArgumentException("Receive organization must be sender, type, or flat");
        d.put("receiveOrganization", mode);
        save();
    }

    // ---------- shares ----------

    @SuppressWarnings("unchecked")
    public synchronized List<Map<String, Object>> shares() {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Object o : (List<Object>) d.get("shares")) if (o instanceof Map) out.add(new LinkedHashMap<>((Map<String, Object>) o));
        return out;
    }

    public synchronized boolean shareExpired(String name) {
        for (Map<String, Object> share : shares()) {
            if (!name.equals(String.valueOf(share.get("name")))) continue;
            long expiry = share.get("expiresAt") instanceof Number n ? n.longValue() : 0L;
            return expiry > 0 && System.currentTimeMillis() >= expiry;
        }
        return false;
    }

    @SuppressWarnings("unchecked")
    public synchronized String addShare(String name, Path path) {
        return addShare(name, path, 0L);
    }

    /** expiresAtMillis is an absolute epoch timestamp; zero means no expiry. */
    @SuppressWarnings("unchecked")
    public synchronized String addShare(String name, Path path, long expiresAtMillis) {
        if (expiresAtMillis < 0) throw new IllegalArgumentException("Share expiry cannot be negative");
        List<Object> l = (List<Object>) d.get("shares");
        Set<String> used = new HashSet<>();
        for (Object o : l) if (o instanceof Map<?, ?> m) used.add(String.valueOf(m.get("name")));
        String base = cleanName(name, "Shared").replace('/', '_').replace('\\', '_');
        String n = base;
        for (int i = 2; used.contains(n); i++) n = base + " (" + i + ")";
        l.add(Json.map("name", n, "path", path.toAbsolutePath().toString(), "expiresAt", expiresAtMillis));
        save();
        return n;
    }

    /** Empty allowlists mean legacy-compatible access for all paired devices; a non-empty list is explicit. */
    public synchronized boolean shareAllowsPeer(String name, String peerId) {
        for (Map<String, Object> share : shares()) {
            if (!name.equals(String.valueOf(share.get("name")))) continue;
            long expiry = share.get("expiresAt") instanceof Number n ? n.longValue() : 0L;
            if (expiry > 0 && System.currentTimeMillis() >= expiry) return false;
            Object raw = share.get("allowedPeers");
            if (!(raw instanceof List<?> allowed) || allowed.isEmpty()) return true;
            return allowed.stream().anyMatch(x -> x instanceof String id && id.equals(peerId));
        }
        return false;
    }

    @SuppressWarnings("unchecked")
    public synchronized boolean updateShareAllowedPeers(String name, Collection<String> peerIds) {
        List<Object> l = (List<Object>) d.get("shares");
        for (Object o : l) {
            if (o instanceof Map<?, ?> raw && name.equals(raw.get("name"))) {
                Map<String, Object> share = (Map<String, Object>) raw;
                LinkedHashSet<String> clean = new LinkedHashSet<>();
                if (peerIds != null) for (String id : peerIds) {
                    if (id != null && !id.isBlank() && id.length() <= 128) clean.add(id);
                }
                share.put("allowedPeers", new ArrayList<>(clean));
                share.put("peerAllowlistRestricted", !clean.isEmpty());
                save();
                securityEvent("share_permissions_changed", "", "Updated the device allowlist for shared item " + name);
                return true;
            }
        }
        return false;
    }

    @SuppressWarnings("unchecked")
    public synchronized boolean removeShare(String name) {
        List<Object> l = (List<Object>) d.get("shares");
        boolean r = l.removeIf(o -> o instanceof Map<?, ?> m && name.equals(m.get("name")));
        if (r) save();
        return r;
    }

    // ---------- remembered peers (pairing codes, manual addresses) ----------

    @SuppressWarnings("unchecked")
    private Map<String, Object> peersMap() { return (Map<String, Object>) d.get("peers"); }

    @SuppressWarnings("unchecked")
    private Map<String, Object> peerEntry(String id) {
        Object o = peersMap().get(id);
        if (o instanceof Map) return (Map<String, Object>) o;
        Map<String, Object> m = new LinkedHashMap<>();
        peersMap().put(id, m);
        return m;
    }

    public synchronized String peerCode(String id) {
        Object p = peersMap().get(id);
        if (p instanceof Map<?, ?> m && m.get("code") instanceof String c && !c.isEmpty()) return c;
        return null;
    }

    @SuppressWarnings("unchecked")
    private List<Object> blockedPeers() { return (List<Object>) d.get("blockedPeers"); }

    public synchronized boolean peerBlocked(String id) { return blockedPeers().contains(id); }

    public synchronized void setPeerCode(String id, String code) {
        Map<String, Object> peer = peerEntry(id);
        peer.put("code", code);
        peer.put("pairingConfirmationPending", true);
        blockedPeers().remove(id);
        save();
        securityEvent("peer_pairing_credential_updated", id, "Saved or refreshed the peer pairing credential");
    }

    public synchronized boolean peerPairingConfirmationPending(String id) {
        Object value = peersMap().get(id);
        return value instanceof Map<?, ?> peer && Boolean.TRUE.equals(peer.get("pairingConfirmationPending"));
    }

    /** Finalize first contact and optionally replace a temporary code with the long-lived session code. */
    public synchronized void completePeerPairing(String id, String permanentCode) {
        Map<String, Object> peer = peerEntry(id);
        if (permanentCode != null && normalizeCode(permanentCode).length() == CODE_LENGTH)
            peer.put("code", normalizeCode(permanentCode));
        peer.remove("pairingConfirmationPending");
        save();
        securityEvent("peer_pairing_completed", id, "Completed secure device pairing and stored the persistent session credential");
    }

    public synchronized void clearPeerCode(String id) {
        Object value = peersMap().get(id);
        if (value instanceof Map<?, ?> raw) {
            @SuppressWarnings("unchecked") Map<String, Object> peer = (Map<String, Object>) raw;
            peer.remove("code");
            peer.remove("pairingConfirmationPending");
            peer.put("autoAccept", false);
            if (!blockedPeers().contains(id)) blockedPeers().add(id);
            save();
            securityEvent("device_revoked", id, "Device pairing credential revoked");
        }
    }

    public synchronized void rememberPeer(String id, String name, String host, int port, boolean manual) {
        Map<String, Object> p = peerEntry(id);
        p.put("name", name);
        p.put("host", host);
        p.put("port", (long) port);
        if (manual) p.put("manual", true);
        save();
    }

    /** Update the address of a peer we already remember; does nothing (and no disk write) if nothing changed. */
    public synchronized void updateKnownAddress(String id, String name, String host, int port) {
        updateKnownAddress(id, name, host, port, "Unknown");
    }

    public synchronized void updateKnownAddress(String id, String name, String host, int port, String platform) {
        Object o = peersMap().get(id);
        if (!(o instanceof Map)) return;
        @SuppressWarnings("unchecked") Map<String, Object> p = (Map<String, Object>) o;
        boolean changed = !name.equals(p.get("name")) || !host.equals(p.get("host"))
                || !Long.valueOf(port).equals(p.get("port")) || (platform != null && !platform.equals(p.get("platform")));
        if (!changed) return;
        p.put("name", name); p.put("host", host); p.put("port", (long) port);
        if (platform != null && !platform.isBlank() && !platform.equals("Unknown")) p.put("platform", platform);
        save();
    }

    /** Per-device profile fields used by the device ecosystem. Unknown fields are preserved. */
    public synchronized Map<String, Object> peerProfile(String id) {
        Object value = peersMap().get(id);
        Map<String, Object> profile = new LinkedHashMap<>();
        if (value instanceof Map<?, ?> map) {
            Object alias = map.get("alias");
            Object group = map.get("group");
            Object favorite = map.get("favorite");
            Object autoAccept = map.get("autoAccept");
            if (alias instanceof String) profile.put("alias", alias);
            if (group instanceof String) profile.put("group", group);
            Object icon = map.get("icon");
            if (icon instanceof String s && Set.of("💻","🖥️","📱","💼","🏠","🦊","🖥","🎮","📦","✨").contains(s)) profile.put("icon", s);
            profile.put("favorite", Boolean.TRUE.equals(favorite));
            profile.put("autoAccept", Boolean.TRUE.equals(autoAccept));
            profile.put("allowReceive", !Boolean.FALSE.equals(map.get("allowReceive")));
            profile.put("allowBrowse", !Boolean.FALSE.equals(map.get("allowBrowse")));
            profile.put("allowDownload", map.containsKey("allowDownload")
                    ? !Boolean.FALSE.equals(map.get("allowDownload")) : !Boolean.FALSE.equals(map.get("allowBrowse")));
            profile.put("allowUpload", map.containsKey("allowUpload")
                    ? !Boolean.FALSE.equals(map.get("allowUpload")) : !Boolean.FALSE.equals(map.get("allowReceive")));
            profile.put("allowClipboard", !Boolean.FALSE.equals(map.get("allowClipboard")));
            profile.put("allowSyncDelete", Boolean.TRUE.equals(map.get("allowSyncDelete")));
        }
        return profile;
    }

    public synchronized void updatePeerProfile(String id, String alias, String group, boolean favorite, boolean autoAccept) {
        updatePeerProfile(id, alias, group, favorite, autoAccept, null);
    }

    public synchronized void updatePeerProfile(String id, String alias, String group, boolean favorite, boolean autoAccept, String icon) {
        Map<String, Object> peer = peerEntry(id);
        String cleanAlias = cleanName(alias, "");
        String cleanGroup = cleanName(group, "");
        peer.put("alias", cleanAlias);
        peer.put("group", cleanGroup);
        peer.put("favorite", favorite);
        peer.put("autoAccept", autoAccept);
        if (icon != null && Set.of("", "💻","🖥️","📱","💼","🏠","🦊","🖥","🎮","📦","✨").contains(icon)) {
            if (icon.isEmpty()) peer.remove("icon"); else peer.put("icon", icon);
        }
        save();
    }

    public synchronized boolean peerAutoAccept(String id) {
        Object value = peersMap().get(id);
        return value instanceof Map<?, ?> map && Boolean.TRUE.equals(map.get("autoAccept"));
    }

    public synchronized boolean peerPermission(String id, String permission) {
        Object value = peersMap().get(id);
        if (!(value instanceof Map<?, ?> map)) return false;
        if (permission.equals("allowSyncDelete")) return Boolean.TRUE.equals(map.get(permission));
        if (permission.equals("allowDownload"))
            return map.containsKey(permission) ? !Boolean.FALSE.equals(map.get(permission)) : !Boolean.FALSE.equals(map.get("allowBrowse"));
        if (permission.equals("allowUpload"))
            return map.containsKey(permission) ? !Boolean.FALSE.equals(map.get(permission)) : !Boolean.FALSE.equals(map.get("allowReceive"));
        return !Boolean.FALSE.equals(map.get(permission)); // Existing paired devices retain their prior permissions.
    }

    public synchronized void updatePeerPermissions(String id, boolean allowReceive, boolean allowBrowse, boolean allowClipboard) {
        updatePeerPermissions(id, allowReceive, allowBrowse, allowClipboard, false);
    }

    public synchronized void updatePeerPermissions(String id, boolean allowReceive, boolean allowBrowse, boolean allowClipboard, boolean allowSyncDelete) {
        updatePeerPermissions(id, allowReceive, allowBrowse, allowBrowse, allowReceive, allowClipboard, allowSyncDelete);
    }

    /** Fine-grained remote access controls. The old overload remains for API compatibility. */
    public synchronized void updatePeerPermissions(String id, boolean allowReceive, boolean allowBrowse,
            boolean allowDownload, boolean allowUpload, boolean allowClipboard, boolean allowSyncDelete) {
        Map<String, Object> peer = peerEntry(id);
        peer.put("allowReceive", allowReceive);
        peer.put("allowBrowse", allowBrowse);
        peer.put("allowDownload", allowDownload);
        peer.put("allowUpload", allowUpload);
        peer.put("allowClipboard", allowClipboard);
        peer.put("allowSyncDelete", allowSyncDelete);
        if (!allowReceive) peer.put("autoAccept", false);
        save();
        securityEvent("permissions_changed", id, "Updated granular device permissions");
    }

    public synchronized void forgetPeer(String id) {
        peersMap().remove(id);
        if (!blockedPeers().contains(id)) blockedPeers().add(id);
        save();
        securityEvent("device_forgotten_and_revoked", id, "Removed the device profile and blocked its identity");
    }

    @SuppressWarnings("unchecked")
    public synchronized Map<String, Map<String, Object>> knownPeers() {
        Map<String, Map<String, Object>> out = new LinkedHashMap<>();
        for (Map.Entry<String, Object> e : peersMap().entrySet())
            if (e.getValue() instanceof Map) out.put(e.getKey(), new LinkedHashMap<>((Map<String, Object>) e.getValue()));
        return out;
    }
}
