package lt.net;

import lt.Json;

import javax.crypto.Cipher;
import javax.crypto.KeyAgreement;
import javax.crypto.Mac;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.PBEKeySpec;
import javax.crypto.spec.SecretKeySpec;
import java.io.*;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.security.spec.X509EncodedKeySpec;
import java.util.Arrays;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * One connection between two devices.
 *
 * Handshake (both sides know the same pairing code, which is the code shown on the SERVER device):
 *   1. client -> server : hello  (id, name, random nonce, ephemeral X25519 key, "I want encryption" flag)
 *   2. server -> client : hello
 *   3. client -> server : HMAC(codeKey, "C" + hash(both hellos))
 *   4. server -> client : HMAC(codeKey, "S" + hash(both hellos))      (so the client knows the server has the code too)
 *   codeKey = PBKDF2(pairing code)
 *
 * After that, messages are frames: [4-byte length][type byte + body].
 * If the session is encrypted, each frame is AES-256-GCM with keys derived from
 * the X25519 shared secret + the code key (separate key per direction, counter nonces).
 * A session is encrypted when EITHER device has encryption turned on.
 */
public final class SecureChannel implements Closeable {
    public static final int MAX_FRAME = 4 * 1024 * 1024;
    public static final byte T_JSON = 1, T_DATA = 3, T_END = 4;

    private static final byte[] MAGIC = {'L', 'T', 'F', '2'};
    private static final SecureRandom RNG = new SecureRandom();
    private static final ConcurrentHashMap<String, byte[]> CODE_KEYS = new ConcurrentHashMap<>();
    private static final byte[] SALT = "LANTransfer-pairing-v1".getBytes(StandardCharsets.UTF_8);
    private static final int PBKDF2_ITERATIONS = 120_000;

    public record Identity(String id, String name, KeyPair signingKey) {
        public Identity(String id, String name) { this(id, name, ephemeralIdentityKey()); }
        private static KeyPair ephemeralIdentityKey() {
            try { return KeyPairGenerator.getInstance("Ed25519").generateKeyPair(); }
            catch (GeneralSecurityException e) { throw new IllegalStateException("Ed25519 unavailable", e); }
        }
    }

    public record Frame(byte type, byte[] body) {}

    /** The other side does not have the same pairing code (or refused us). */
    public static final class AuthException extends IOException {
        public AuthException(String m) { super(m); }
    }

    /** The other side only wanted to see who we are (device probe) and hung up. Not an error. */
    public static final class ProbeClosed extends IOException {
        public ProbeClosed() { super("probe"); }
    }

    private final PeerTransport transport;
    private final DataInputStream in;
    private final DataOutputStream out;
    public final String peerId, peerName;
    public final boolean encrypted;
    public final byte[] peerSigningKey;
    private final boolean authenticatedWithOneTimeCode;
    private final SecretKeySpec sendKey, recvKey;
    private long sendCtr, recvCtr;
    private final Object sendLock = new Object();

    private SecureChannel(PeerTransport transport, DataInputStream in, DataOutputStream out, String peerId, String peerName,
                          boolean encrypted, byte[] sendKey, byte[] recvKey, byte[] peerSigningKey,
                          boolean authenticatedWithOneTimeCode) {
        this.transport = transport;
        this.in = in;
        this.out = out;
        this.peerId = peerId;
        this.peerName = peerName;
        this.encrypted = encrypted;
        this.peerSigningKey = peerSigningKey.clone();
        this.authenticatedWithOneTimeCode = authenticatedWithOneTimeCode;
        this.sendKey = encrypted ? new SecretKeySpec(sendKey, "AES") : null;
        this.recvKey = encrypted ? new SecretKeySpec(recvKey, "AES") : null;
    }

    // ================= handshake =================

    private static final class Hello {
        String id, name;
        byte[] nonce, pub, signingPub;
        boolean enc;
    }

    public static SecureChannel client(Socket s, Identity me, String code, boolean wantEnc, String expectPeerId) throws IOException {
        return client(new SocketPeerTransport(s), me, code, wantEnc, expectPeerId);
    }

    public static SecureChannel client(PeerTransport transport, Identity me, String code, boolean wantEnc, String expectPeerId) throws IOException {
        try {
            transport.setReadTimeout(15_000);
            DataInputStream in = new DataInputStream(new BufferedInputStream(transport.input(), 1 << 16));
            DataOutputStream out = new DataOutputStream(new BufferedOutputStream(transport.output(), 1 << 16));
            KeyPair kp = newKeyPair();
            byte[] myRaw = encodeHello(me, randomBytes(16), kp.getPublic().getEncoded(), wantEnc);
            writeRaw(out, myRaw);
            byte[] theirRaw = readRaw(in, 4096);
            Hello th = parseHello(theirRaw);
            if (expectPeerId != null && !expectPeerId.equals(th.id)) throw new IOException("That address now belongs to a different device");

            byte[] codeKey = codeKey(code);
            byte[] transcript = sha256(concat(myRaw, theirRaw));
            writeRaw(out, hmac(codeKey, concat(new byte[]{'C'}, transcript)));
            writeRaw(out, sign(me, transcript));
            byte[] serverProof;
            try {
                serverProof = readRaw(in, 64);
            } catch (IOException e) {
                throw new AuthException("Wrong pairing code");
            }
            if (!MessageDigest.isEqual(serverProof, hmac(codeKey, concat(new byte[]{'S'}, transcript))))
                throw new AuthException("Wrong pairing code");
            byte[] serverSignature = readRaw(in, 256);
            verify(th.signingPub, transcript, serverSignature);

            byte[] z = agree(kp.getPrivate(), th.pub);
            boolean enc = wantEnc || th.enc;
            byte[] c2s = hmac(codeKey, concat(z, transcript, "c2s".getBytes(StandardCharsets.US_ASCII)));
            byte[] s2c = hmac(codeKey, concat(z, transcript, "s2c".getBytes(StandardCharsets.US_ASCII)));
            transport.setReadTimeout(60_000);
            return new SecureChannel(transport, in, out, th.id, th.name, enc, c2s, s2c, th.signingPub, false);
        } catch (GeneralSecurityException e) {
            throw new IOException("Security error: " + e.getMessage(), e);
        }
    }

    public static SecureChannel server(Socket s, Identity me, String code, boolean wantEnc) throws IOException {
        return server(new SocketPeerTransport(s), me, code, null, wantEnc);
    }

    /** Backward-compatible handshake that may also accept a temporary one-time code. */
    public static SecureChannel server(Socket s, Identity me, String code, String oneTimeCode, boolean wantEnc) throws IOException {
        return server(new SocketPeerTransport(s), me, code, oneTimeCode, wantEnc);
    }

    public static SecureChannel server(PeerTransport transport, Identity me, String code, boolean wantEnc) throws IOException {
        return server(transport, me, code, null, wantEnc);
    }

    /** Transport-neutral handshake that may also accept a temporary one-time code. */
    public static SecureChannel server(PeerTransport transport, Identity me, String code, String oneTimeCode, boolean wantEnc) throws IOException {
        try {
            transport.setReadTimeout(15_000);
            DataInputStream in = new DataInputStream(new BufferedInputStream(transport.input(), 1 << 16));
            DataOutputStream out = new DataOutputStream(new BufferedOutputStream(transport.output(), 1 << 16));
            byte[] theirRaw = readRaw(in, 4096);
            Hello th = parseHello(theirRaw);
            KeyPair kp = newKeyPair();
            byte[] myRaw = encodeHello(me, randomBytes(16), kp.getPublic().getEncoded(), wantEnc);
            writeRaw(out, myRaw);

            byte[] codeKey = codeKey(code);
            byte[] oneTimeKey = oneTimeCode == null ? null : codeKey(oneTimeCode);
            byte[] transcript = sha256(concat(theirRaw, myRaw));
            byte[] proof;
            try {
                proof = readRaw(in, 64);
            } catch (EOFException e) {
                throw new ProbeClosed();
            }
            boolean primaryMatches = MessageDigest.isEqual(proof, hmac(codeKey, concat(new byte[]{'C'}, transcript)));
            boolean oneTimeMatches = oneTimeKey != null
                    && MessageDigest.isEqual(proof, hmac(oneTimeKey, concat(new byte[]{'C'}, transcript)));
            if (!primaryMatches && !oneTimeMatches)
                throw new AuthException("Wrong pairing code from " + transport.remoteAddress());
            boolean usedOneTimeCode = !primaryMatches && oneTimeMatches;
            if (usedOneTimeCode) codeKey = oneTimeKey;
            byte[] clientSignature = readRaw(in, 256);
            verify(th.signingPub, transcript, clientSignature);
            writeRaw(out, hmac(codeKey, concat(new byte[]{'S'}, transcript)));
            writeRaw(out, sign(me, transcript));

            byte[] z = agree(kp.getPrivate(), th.pub);
            boolean enc = wantEnc || th.enc;
            byte[] c2s = hmac(codeKey, concat(z, transcript, "c2s".getBytes(StandardCharsets.US_ASCII)));
            byte[] s2c = hmac(codeKey, concat(z, transcript, "s2c".getBytes(StandardCharsets.US_ASCII)));
            transport.setReadTimeout(60_000);
            return new SecureChannel(transport, in, out, th.id, th.name, enc, s2c, c2s, th.signingPub, usedOneTimeCode);
        } catch (GeneralSecurityException e) {
            throw new IOException("Security error: " + e.getMessage(), e);
        }
    }

    /** Connect, learn the other device's id and name, and stop. Needs no pairing code. */
    public static Identity probe(Socket s, Identity me) throws IOException {
        return probe(new SocketPeerTransport(s), me);
    }

    public static Identity probe(PeerTransport transport, Identity me) throws IOException {
        try {
            transport.setReadTimeout(5_000);
            DataInputStream in = new DataInputStream(new BufferedInputStream(transport.input(), 4096));
            DataOutputStream out = new DataOutputStream(new BufferedOutputStream(transport.output(), 4096));
            KeyPair kp = newKeyPair();
            writeRaw(out, encodeHello(me, randomBytes(16), kp.getPublic().getEncoded(), false));
            Hello th = parseHello(readRaw(in, 4096));
            return new Identity(th.id, th.name);
        } catch (GeneralSecurityException e) {
            throw new IOException(e.getMessage(), e);
        }
    }

    private static byte[] encodeHello(Identity me, byte[] nonce, byte[] pub, boolean enc) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        DataOutputStream d = new DataOutputStream(b);
        d.write(MAGIC);
        d.writeUTF(me.id());
        d.writeUTF(me.name());
        d.write(nonce);
        d.writeShort(pub.length);
        d.write(pub);
        d.writeBoolean(enc);
        if (me.signingKey() == null) throw new IOException("Persistent device identity is required");
        byte[] signingPub = me.signingKey().getPublic().getEncoded();
        d.writeShort(signingPub.length);
        d.write(signingPub);
        return b.toByteArray();
    }

    private static Hello parseHello(byte[] raw) throws IOException {
        DataInputStream d = new DataInputStream(new ByteArrayInputStream(raw));
        byte[] m = new byte[4];
        d.readFully(m);
        if (!Arrays.equals(m, MAGIC)) throw new IOException("Not a KitsuneLink device (or a different version)");
        Hello h = new Hello();
        h.id = d.readUTF();
        h.name = d.readUTF();
        if (h.id.isEmpty() || h.id.length() > 100 || h.name.length() > 200) throw new IOException("Bad hello");
        h.nonce = new byte[16];
        d.readFully(h.nonce);
        int n = d.readUnsignedShort();
        if (n < 16 || n > 256) throw new IOException("Bad key");
        h.pub = new byte[n];
        d.readFully(h.pub);
        h.enc = d.readBoolean();
        int signingLength = d.readUnsignedShort();
        if (signingLength < 32 || signingLength > 256) throw new IOException("Bad identity key");
        h.signingPub = new byte[signingLength];
        d.readFully(h.signingPub);
        if (d.available() != 0) throw new IOException("Trailing handshake data");
        return h;
    }

    private static void writeRaw(DataOutputStream out, byte[] b) throws IOException {
        out.writeInt(b.length);
        out.write(b);
        out.flush();
    }

    private static byte[] readRaw(DataInputStream in, int max) throws IOException {
        int n = in.readInt();
        if (n < 0 || n > max) throw new IOException("Bad handshake message");
        byte[] b = new byte[n];
        in.readFully(b);
        return b;
    }

    // ================= crypto helpers =================

    private static byte[] sign(Identity identity, byte[] transcript) throws IOException {
        try {
            Signature signature = Signature.getInstance("Ed25519");
            signature.initSign(identity.signingKey().getPrivate());
            signature.update(transcript);
            return signature.sign();
        } catch (GeneralSecurityException e) { throw new IOException("Could not sign handshake", e); }
    }

    private static void verify(byte[] encodedPublicKey, byte[] transcript, byte[] signed) throws IOException {
        try {
            PublicKey key = KeyFactory.getInstance("Ed25519").generatePublic(new X509EncodedKeySpec(encodedPublicKey));
            Signature signature = Signature.getInstance("Ed25519");
            signature.initVerify(key);
            signature.update(transcript);
            if (!signature.verify(signed)) throw new IOException("Invalid device identity signature");
        } catch (GeneralSecurityException e) { throw new IOException("Invalid device identity key", e); }
    }

    private static byte[] codeKey(String code) throws GeneralSecurityException {
        String norm = lt.Config.normalizeCode(code);
        byte[] cached = CODE_KEYS.get(norm);
        if (cached != null) return cached;
        SecretKeyFactory f = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256");
        byte[] k = f.generateSecret(new PBEKeySpec(norm.toCharArray(), SALT, PBKDF2_ITERATIONS, 256)).getEncoded();
        CODE_KEYS.put(norm, k);
        return k;
    }

    private static KeyPair newKeyPair() throws GeneralSecurityException {
        return KeyPairGenerator.getInstance("X25519").generateKeyPair();
    }

    private static byte[] agree(PrivateKey priv, byte[] pubEncoded) throws GeneralSecurityException {
        PublicKey pub = KeyFactory.getInstance("X25519").generatePublic(new X509EncodedKeySpec(pubEncoded));
        KeyAgreement ka = KeyAgreement.getInstance("X25519");
        ka.init(priv);
        ka.doPhase(pub, true);
        return ka.generateSecret();
    }

    private static byte[] hmac(byte[] key, byte[] data) throws GeneralSecurityException {
        Mac m = Mac.getInstance("HmacSHA256");
        m.init(new SecretKeySpec(key, "HmacSHA256"));
        return m.doFinal(data);
    }

    private static byte[] sha256(byte[] data) throws GeneralSecurityException {
        return MessageDigest.getInstance("SHA-256").digest(data);
    }

    private static byte[] randomBytes(int n) {
        byte[] b = new byte[n];
        RNG.nextBytes(b);
        return b;
    }

    private static byte[] concat(byte[]... parts) {
        int n = 0;
        for (byte[] p : parts) n += p.length;
        byte[] r = new byte[n];
        int o = 0;
        for (byte[] p : parts) {
            System.arraycopy(p, 0, r, o, p.length);
            o += p.length;
        }
        return r;
    }

    /** One Cipher object per direction, reused for every frame (each frame still gets its own nonce). */
    private Cipher sendCipher, recvCipher;

    private byte[] gcm(int mode, SecretKeySpec key, long counter, byte[] data) throws IOException {
        try {
            byte[] nonce = new byte[12];
            for (int i = 0; i < 8; i++) nonce[11 - i] = (byte) (counter >>> (8 * i));
            Cipher c;
            if (mode == Cipher.ENCRYPT_MODE) {
                if (sendCipher == null) sendCipher = Cipher.getInstance("AES/GCM/NoPadding");
                c = sendCipher;
            } else {
                if (recvCipher == null) recvCipher = Cipher.getInstance("AES/GCM/NoPadding");
                c = recvCipher;
            }
            c.init(mode, key, new GCMParameterSpec(128, nonce));
            return c.doFinal(data);
        } catch (GeneralSecurityException e) {
            throw new IOException("Encryption error (tampered or corrupted data)", e);
        }
    }

    // ================= frames =================

    public void send(byte type, byte[] body, int off, int len) throws IOException {
        if (len > MAX_FRAME) throw new IOException("Frame too large");
        synchronized (sendLock) {
            if (!encrypted) {
                out.writeInt(len + 1);
                out.writeByte(type);
                out.write(body, off, len);
            } else {
                byte[] pt = new byte[len + 1];
                pt[0] = type;
                System.arraycopy(body, off, pt, 1, len);
                byte[] ct = gcm(Cipher.ENCRYPT_MODE, sendKey, sendCtr++, pt);
                out.writeInt(ct.length);
                out.write(ct);
            }
            out.flush();
        }
    }

    public void sendJson(Map<String, Object> m) throws IOException {
        byte[] b = Json.write(m).getBytes(StandardCharsets.UTF_8);
        send(T_JSON, b, 0, b.length);
    }

    public Frame recv() throws IOException {
        int n = in.readInt();
        if (n < 1 || n > MAX_FRAME + 64) throw new IOException("Bad frame size");
        byte[] buf = new byte[n];
        in.readFully(buf);
        if (encrypted) {
            buf = gcm(Cipher.DECRYPT_MODE, recvKey, recvCtr++, buf);
            if (buf.length < 1) throw new IOException("Bad frame");
        }
        return new Frame(buf[0], Arrays.copyOfRange(buf, 1, buf.length));
    }

    public Map<String, Object> recvJson() throws IOException {
        Frame f = recv();
        if (f.type() != T_JSON) throw new IOException("Protocol error: expected a message");
        try {
            return Json.parseObject(new String(f.body(), StandardCharsets.UTF_8));
        } catch (IllegalArgumentException e) {
            throw new IOException("Protocol error: bad message");
        }
    }

    public static void forgetCode(String code) {
        if (code != null) CODE_KEYS.remove(lt.Config.normalizeCode(code));
    }

    public boolean authenticatedWithOneTimeCode() { return authenticatedWithOneTimeCode; }

    public void setReadTimeout(int ms) throws IOException { transport.setReadTimeout(ms); }

    public String remoteIp() { return transport.remoteAddress(); }

    @Override
    public void close() {
        try { transport.close(); } catch (IOException ignored) { }
    }
}
