package io.github.xsend.core;

import java.util.List;

public interface XsendListener {
    default void onPeersChanged(List<Peer> peers) {}
    default void onTrustChanged() {}
    default void onPairingRequest(String requestId, Peer peer, String securityCode) {}
    default void onTransferChanged(TransferModels.TransferProgress progress) {}
    default void onWebChanged() {}
}
