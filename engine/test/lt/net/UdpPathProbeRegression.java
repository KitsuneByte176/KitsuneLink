package lt.net;

import java.net.DatagramSocket;
import java.net.InetSocketAddress;
import java.util.concurrent.atomic.AtomicReference;

public final class UdpPathProbeRegression {
    public static void main(String[] args) throws Exception {
        try (DatagramSocket left = new DatagramSocket(0);
             DatagramSocket right = new DatagramSocket(0)) {
            left.setSoTimeout(0);
            right.setSoTimeout(0);
            AtomicReference<Boolean> leftResult = new AtomicReference<>();
            AtomicReference<Boolean> rightResult = new AtomicReference<>();
            AtomicReference<Throwable> failure = new AtomicReference<>();
            Thread a = new Thread(() -> runProbe(left, new InetSocketAddress("127.0.0.1", right.getLocalPort()), leftResult, failure));
            Thread b = new Thread(() -> runProbe(right, new InetSocketAddress("127.0.0.1", left.getLocalPort()), rightResult, failure));
            a.start(); b.start();
            a.join(5_000); b.join(5_000);
            if (a.isAlive() || b.isAlive()) throw new AssertionError("UDP path probes did not terminate");
            if (failure.get() != null) throw new AssertionError("UDP path probe failed", failure.get());
            if (!Boolean.TRUE.equals(leftResult.get()) || !Boolean.TRUE.equals(rightResult.get()))
                throw new AssertionError("simultaneous UDP probes did not confirm both directions");
        }
        System.out.println("UdpPathProbeRegression: PASS");
    }
    private static void runProbe(DatagramSocket socket, InetSocketAddress remote,
                                 AtomicReference<Boolean> result, AtomicReference<Throwable> failure) {
        try { result.set(UdpPathProbe.probe(socket, remote, 2_000)); }
        catch (Throwable ex) { failure.compareAndSet(null, ex); }
    }
}