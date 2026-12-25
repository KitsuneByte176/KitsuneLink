package lt;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;

/** OS-backed storage for the local Ed25519 PKCS#8 private key.
 * Linux uses Secret Service (secret-tool), macOS uses Keychain (Security.framework via Swift),
 * and Windows uses DPAPI CurrentUser protection. Returns unavailable only when the platform
 * helper is not installed; operational errors are surfaced so callers can fail closed.
 */
final class NativeCredentialStore {
    private final Path home;
    private final String account;
    private final String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
    private static final String SERVICE = "KitsuneLink.DeviceIdentity";

    NativeCredentialStore(Path home, String account) { this.home = home; this.account = account; }

    boolean supported() {
        if (os.contains("win")) return commandExists("powershell.exe");
        if (os.contains("mac")) return commandExists("swift");
        if (os.contains("linux")) return commandExists("secret-tool");
        return false;
    }

    byte[] read() throws IOException {
        if (!supported()) return null;
        if (os.contains("linux")) return run(new String[]{"secret-tool", "lookup", "service", SERVICE, "account", account}, null, true, true);
        if (os.contains("mac")) return mac("read", null);
        return windows("read", null);
    }

    void write(byte[] secret) throws IOException {
        if (!supported()) throw new IOException("No native credential-store helper is available");
        if (os.contains("linux")) run(new String[]{"secret-tool", "store", "--label=KitsuneLink device identity", "service", SERVICE, "account", account}, secret, false, false);
        else if (os.contains("mac")) mac("write", secret);
        else windows("write", secret);
    }

    private byte[] mac(String operation, byte[] input) throws IOException {
        // Secret material is transported over stdin/stdout, never in process arguments.
        String script = "import Foundation\nimport Security\nlet service=CommandLine.arguments[1]\nlet account=CommandLine.arguments[2]\nlet op=CommandLine.arguments[3]\nlet query:[String:Any]=[kSecClass as String:kSecClassGenericPassword,kSecAttrService as String:service,kSecAttrAccount as String:account]\nif op == \"read\" { var q=query; q[kSecReturnData as String]=true; q[kSecMatchLimit as String]=kSecMatchLimitOne; var result:CFTypeRef?; let status=SecItemCopyMatching(q as CFDictionary,&result); if status == errSecItemNotFound { exit(3) }; guard status == errSecSuccess, let data=result as? Data else { exit(4) }; FileHandle.standardOutput.write(data) } else { let data=FileHandle.standardInput.readDataToEndOfFile(); let status=SecItemAdd((query.merging([kSecValueData as String:data,kSecAttrAccessible as String:kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly]) { $1 }) as CFDictionary,nil); if status == errSecDuplicateItem { let update=[kSecValueData as String:data]; let s=SecItemUpdate(query as CFDictionary,update as CFDictionary); if s != errSecSuccess { exit(5) } } else if status != errSecSuccess { exit(6) } }";
        return run(new String[]{"swift", "-e", script, SERVICE, account, operation}, input, operation.equals("read"), false);
    }

    private byte[] windows(String operation, byte[] input) throws IOException {
        Path encrypted = home.resolve("identity.key.dpapi").toAbsolutePath();
        String pathB64 = Base64.getEncoder().encodeToString(encrypted.toString().getBytes(StandardCharsets.UTF_8));
        String script = "$ErrorActionPreference='Stop'; Add-Type -AssemblyName System.Security; $p=[Text.Encoding]::UTF8.GetString([Convert]::FromBase64String('"+pathB64+"')); if ('"+operation+"' -eq 'read') { if (!(Test-Path -LiteralPath $p)) { exit 3 }; $b=[IO.File]::ReadAllBytes($p); $v=[Security.Cryptography.ProtectedData]::Unprotect($b,$null,[Security.Cryptography.DataProtectionScope]::CurrentUser); [Console]::OpenStandardOutput().Write($v,0,$v.Length) } else { $s=[Console]::OpenStandardInput(); $m=New-Object IO.MemoryStream; $s.CopyTo($m); $v=[Security.Cryptography.ProtectedData]::Protect($m.ToArray(),$null,[Security.Cryptography.DataProtectionScope]::CurrentUser); [IO.File]::WriteAllBytes($p,$v) }";
        String encoded = Base64.getEncoder().encodeToString(script.getBytes(StandardCharsets.UTF_16LE));
        return run(new String[]{"powershell.exe", "-NoProfile", "-NonInteractive", "-EncodedCommand", encoded}, input, operation.equals("read"), false);
    }

    private static byte[] run(String[] command, byte[] input, boolean outputExpected) throws IOException {
        return run(command, input, outputExpected, false);
    }

    private static byte[] run(String[] command, byte[] input, boolean outputExpected, boolean emptyExitOneMeansMissing) throws IOException {
        Process p = new ProcessBuilder(command)
                // Credential helpers should never be able to deadlock the caller by filling stderr.
                // Diagnostics may contain platform/account details, so keep them out of application logs.
                .redirectError(ProcessBuilder.Redirect.DISCARD)
                .start();
        FutureTask<byte[]> output = new FutureTask<>(() -> readBounded(p.getInputStream(), 64 * 1024));
        Thread reader = new Thread(output, "kitsunelink-credential-output");
        reader.setDaemon(true);
        reader.start();
        try (OutputStream out = p.getOutputStream()) {
            if (input != null) out.write(input);
        } catch (IOException e) {
            p.destroyForcibly();
            throw new IOException("Could not send data to native credential store", e);
        }
        try {
            if (!p.waitFor(15, TimeUnit.SECONDS)) {
                p.destroyForcibly();
                p.getInputStream().close();
                throw new IOException("Native credential store timed out");
            }
            byte[] stdout = output.get(2, TimeUnit.SECONDS);
            int code = p.exitValue();
            if ((code == 3 && outputExpected) || (code == 1 && outputExpected && emptyExitOneMeansMissing && stdout.length == 0))
                return null; // helper's not-found result (secret-tool uses 1 for no matching item)
            if (code != 0) throw new IOException("Native credential store failed (exit " + code + ")");
            return stdout;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            p.destroyForcibly();
            throw new IOException("Interrupted while accessing native credential store", e);
        } catch (ExecutionException | TimeoutException e) {
            p.destroyForcibly();
            throw new IOException("Could not read native credential-store response", e);
        } finally {
            if (p.isAlive()) p.destroyForcibly();
        }
    }

    private static byte[] readBounded(InputStream in, int maxBytes) throws IOException {
        try (InputStream source = in; ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[4096];
            int n;
            while ((n = source.read(buffer)) != -1) {
                if (out.size() + n > maxBytes) throw new IOException("Native credential-store response exceeded size limit");
                out.write(buffer, 0, n);
            }
            return out.toByteArray();
        }
    }

    private static boolean commandExists(String name) {
        try { Process p = new ProcessBuilder(isWindows() ? new String[]{"where", name} : new String[]{"sh", "-c", "command -v " + name}).start(); return p.waitFor() == 0; }
        catch (Exception e) { return false; }
    }
    private static boolean isWindows() { return System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win"); }
}
