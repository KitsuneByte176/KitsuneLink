package lt.net;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.security.spec.X509EncodedKeySpec;
import java.util.*;

/**
 * Signed, short-lived rendezvous data. A signalling service may forward this
 * envelope, but cannot alter the device identity or connection candidates.
 * The signing key must be the same persistent Ed25519 key used by LTF2.
 */
public final class SignedPeerAnnouncement {
    private static final int MAGIC = 0x4B4C4131; // KLA1
    private static final int VERSION = 1;
    public static final int MAX_CANDIDATES = 16;
    public static final long MAX_LIFETIME_MILLIS = 5 * 60 * 1000L;
    private static final int MAX_ENVELOPE_BYTES = 8192;

    private final String deviceId;
    private final long issuedAt;
    private final long expiresAt;
    private final byte[] nonce;
    private final List<PeerCandidate> candidates;
    private final byte[] signingPublicKey;
    private final byte[] signature;

    private SignedPeerAnnouncement(String deviceId, long issuedAt, long expiresAt,
                                   byte[] nonce, List<PeerCandidate> candidates,
                                   byte[] signingPublicKey, byte[] signature) {
        this.deviceId = deviceId;
        this.issuedAt = issuedAt;
        this.expiresAt = expiresAt;
        this.nonce = nonce.clone();
        this.candidates = List.copyOf(candidates);
        this.signingPublicKey = signingPublicKey.clone();
        this.signature = signature.clone();
    }

    public static SignedPeerAnnouncement create(SecureChannel.Identity identity,
                                                  List<PeerCandidate> candidates,
                                                  long nowEpochMillis) throws GeneralSecurityException, IOException {
        Objects.requireNonNull(identity, "identity");
        Objects.requireNonNull(candidates, "candidates");
        if (identity.signingKey() == null) throw new IllegalArgumentException("Persistent signing identity required");
        validateCandidates(identity.id(), candidates, nowEpochMillis);
        byte[] nonce = new byte[16];
        new SecureRandom().nextBytes(nonce);
        long expires = Math.addExact(nowEpochMillis, MAX_LIFETIME_MILLIS);
        byte[] publicKey = identity.signingKey().getPublic().getEncoded();
        byte[] canonical = canonical(identity.id(), nowEpochMillis, expires, nonce, candidates, publicKey);
        Signature signer = Signature.getInstance("Ed25519");
        signer.initSign(identity.signingKey().getPrivate());
        signer.update(canonical);
        return new SignedPeerAnnouncement(identity.id(), nowEpochMillis, expires, nonce,
                candidates, publicKey, signer.sign());
    }

    public byte[] encode() throws IOException {
        byte[] canonical = canonical(deviceId, issuedAt, expiresAt, nonce, candidates, signingPublicKey);
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        DataOutputStream out = new DataOutputStream(bytes);
        out.writeInt(canonical.length);
        out.write(canonical);
        out.writeShort(signature.length);
        out.write(signature);
        out.flush();
        byte[] result = bytes.toByteArray();
        if (result.length > MAX_ENVELOPE_BYTES) throw new IOException("Announcement too large");
        return result;
    }

    public static SignedPeerAnnouncement decodeAndVerify(byte[] encoded, String expectedDeviceId,
                                                           byte[] pinnedSigningKey, long nowEpochMillis)
            throws IOException, GeneralSecurityException {
        if (encoded == null || encoded.length < 64 || encoded.length > MAX_ENVELOPE_BYTES)
            throw new IOException("Invalid announcement size");
        DataInputStream envelope = new DataInputStream(new ByteArrayInputStream(encoded));
        int canonicalLength = envelope.readInt();
        if (canonicalLength < 32 || canonicalLength > MAX_ENVELOPE_BYTES - 6)
            throw new IOException("Invalid announcement payload length");
        byte[] canonical = new byte[canonicalLength];
        envelope.readFully(canonical);
        int signatureLength = envelope.readUnsignedShort();
        if (signatureLength != 64) throw new IOException("Invalid announcement signature length");
        byte[] signature = new byte[signatureLength];
        envelope.readFully(signature);
        if (envelope.available() != 0) throw new IOException("Trailing announcement bytes");

        DataInputStream in = new DataInputStream(new ByteArrayInputStream(canonical));
        if (in.readInt() != MAGIC || in.readUnsignedByte() != VERSION)
            throw new IOException("Unsupported announcement format");
        String deviceId = readString(in, 100);
        long issued = in.readLong(), expires = in.readLong();
        byte[] nonce = new byte[16]; in.readFully(nonce);
        int count = in.readUnsignedByte();
        if (count < 1 || count > MAX_CANDIDATES) throw new IOException("Invalid candidate count");
        List<PeerCandidate> candidates = new ArrayList<>();
        for (int i=0;i<count;i++) {
            String candidateId = readString(in, 100);
            int kind = in.readUnsignedByte();
            if (kind >= PeerCandidate.Kind.values().length) throw new IOException("Invalid candidate type");
            String address = readString(in, 128);
            int port = in.readUnsignedShort();
            long candidateExpiry = in.readLong();
            try {
                candidates.add(new PeerCandidate(candidateId, PeerCandidate.Kind.values()[kind],
                        address, port, candidateExpiry));
            } catch (IllegalArgumentException ex) {
                throw new IOException("Invalid announced candidate", ex);
            }
        }
        int keyLength = in.readUnsignedShort();
        if (keyLength < 32 || keyLength > 256) throw new IOException("Invalid signing key length");
        byte[] publicKey = new byte[keyLength]; in.readFully(publicKey);
        if (in.available() != 0) throw new IOException("Trailing signed announcement data");
        if (expectedDeviceId != null && !expectedDeviceId.equals(deviceId))
            throw new IOException("Announcement device ID does not match expected peer");
        if (pinnedSigningKey != null && !MessageDigest.isEqual(pinnedSigningKey, publicKey))
            throw new IOException("Announcement signing key does not match pinned peer identity");
        if (issued > nowEpochMillis + 30_000 || expires <= nowEpochMillis
                || expires <= issued || expires - issued > MAX_LIFETIME_MILLIS)
            throw new IOException("Announcement is expired or outside its validity window");
        for (PeerCandidate candidate : candidates) {
            if (!deviceId.equals(candidate.deviceId()) || candidate.isExpired(nowEpochMillis)
                    || candidate.expiresAtEpochMillis() > expires)
                throw new IOException("Candidate identity or expiry does not match announcement");
        }
        Signature verifier = Signature.getInstance("Ed25519");
        PublicKey key = KeyFactory.getInstance("Ed25519").generatePublic(new X509EncodedKeySpec(publicKey));
        verifier.initVerify(key); verifier.update(canonical);
        if (!verifier.verify(signature)) throw new IOException("Announcement signature is invalid");
        return new SignedPeerAnnouncement(deviceId, issued, expires, nonce, candidates, publicKey, signature);
    }

    /**
     * Verifies the signature and lifetime of a rendezvous envelope without
     * asserting that its key belongs to a previously trusted peer. Callers may
     * use its candidates only for bounded diagnostics; never authorize LTF2 or
     * a file transfer from this result. Identity trust still comes from LTF2.
     */
    public static SignedPeerAnnouncement decodeAndVerifySelfSigned(byte[] encoded, long nowEpochMillis)
            throws IOException, GeneralSecurityException {
        return decodeAndVerify(encoded, null, null, nowEpochMillis);
    }

    private static void validateCandidates(String id, List<PeerCandidate> candidates, long now) {
        if (candidates.isEmpty() || candidates.size() > MAX_CANDIDATES)
            throw new IllegalArgumentException("Announcement must contain 1..16 candidates");
        for (PeerCandidate candidate : candidates) {
            if (!id.equals(candidate.deviceId()) || candidate.isExpired(now)
                    || candidate.expiresAtEpochMillis() > now + MAX_LIFETIME_MILLIS)
                throw new IllegalArgumentException("Candidate does not belong to this live announcement");
        }
    }

    private static byte[] canonical(String id, long issued, long expires, byte[] nonce,
                                    List<PeerCandidate> candidates, byte[] publicKey) throws IOException {
        if (nonce.length != 16) throw new IOException("Invalid announcement nonce");
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        DataOutputStream out = new DataOutputStream(bytes);
        out.writeInt(MAGIC); out.writeByte(VERSION);
        writeString(out, id, 100);
        out.writeLong(issued); out.writeLong(expires); out.write(nonce);
        out.writeByte(candidates.size());
        for (PeerCandidate c : candidates) {
            writeString(out, c.deviceId(), 100);
            out.writeByte(c.kind().ordinal());
            writeString(out, c.address(), 128);
            out.writeShort(c.port()); out.writeLong(c.expiresAtEpochMillis());
        }
        out.writeShort(publicKey.length); out.write(publicKey); out.flush();
        return bytes.toByteArray();
    }

    private static void writeString(DataOutputStream out, String value, int max) throws IOException {
        byte[] data = value.getBytes(StandardCharsets.UTF_8);
        if (data.length < 1 || data.length > max) throw new IOException("Invalid announcement string");
        out.writeShort(data.length); out.write(data);
    }
    private static String readString(DataInputStream in, int max) throws IOException {
        int length = in.readUnsignedShort();
        if (length < 1 || length > max) throw new IOException("Invalid announcement string length");
        byte[] data = new byte[length]; in.readFully(data);
        String value = new String(data, StandardCharsets.UTF_8);
        if (!Arrays.equals(value.getBytes(StandardCharsets.UTF_8), data)) throw new IOException("Invalid UTF-8");
        return value;
    }

    public String deviceId() { return deviceId; }
    public long issuedAtEpochMillis() { return issuedAt; }
    public long expiresAtEpochMillis() { return expiresAt; }
    public byte[] nonce() { return nonce.clone(); }
    public List<PeerCandidate> candidates() { return candidates; }
    public byte[] signingPublicKey() { return signingPublicKey.clone(); }
}
