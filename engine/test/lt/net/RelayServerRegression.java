package lt.net;

import java.net.ServerSocket;
import java.net.Socket;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.concurrent.*;

public final class RelayServerRegression {
    public static void main(String[] args) throws Exception {
        try (ServerSocket listener = new ServerSocket(0);
             RelayServer relay = new RelayServer(listener)) {
            relay.start();
            byte[] token = new byte[32];
            new SecureRandom().nextBytes(token);
            ExecutorService clients = Executors.newFixedThreadPool(2);
            try {
                Future<byte[]> receiver = clients.submit(() -> {
                    try (Socket raw = new Socket("127.0.0.1", listener.getLocalPort());
                         PeerTransport transport = RelayPeerTransport.connect(raw, token, 1, 5000)) {
                        byte[] received = new byte[5];
                        new java.io.DataInputStream(transport.input()).readFully(received);
                        transport.output().write(new byte[]{9,8,7});
                        transport.output().flush();
                        return received;
                    }
                });
                Future<byte[]> sender = clients.submit(() -> {
                    try (Socket raw = new Socket("127.0.0.1", listener.getLocalPort());
                         PeerTransport transport = RelayPeerTransport.connect(raw, token, 0, 5000)) {
                        transport.output().write(new byte[]{1,2,3,4,5});
                        transport.output().flush();
                        byte[] received = new byte[3];
                        new java.io.DataInputStream(transport.input()).readFully(received);
                        return received;
                    }
                });
                if (!Arrays.equals(sender.get(10, TimeUnit.SECONDS), new byte[]{9,8,7}))
                    throw new AssertionError("reverse relay stream mismatch");
                if (!Arrays.equals(receiver.get(10, TimeUnit.SECONDS), new byte[]{1,2,3,4,5}))
                    throw new AssertionError("forward relay stream mismatch");
            } finally {
                clients.shutdownNow();
            }
        }
        System.out.println("RelayServerRegression: PASS");
    }
}
