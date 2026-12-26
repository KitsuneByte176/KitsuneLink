package lt.net;

import java.io.IOException;
import java.util.function.Consumer;

/**
 * Optional provider for reliable direct peer transports. The core engine stays
 * independent of native WebRTC libraries; desktop/mobile builds supply a
 * provider through ServiceLoader.
 */
public interface DirectTransportProvider {
    Session answer(String authenticatedPeerId, String offerSdp,
                   Consumer<PeerTransport> incomingTransport) throws IOException;

    interface Session extends AutoCloseable {
        String answerSdp();
        String restart(String remoteOfferSdp) throws IOException;
        default void onClosed(Runnable callback) { }
        @Override void close();
    }
}
