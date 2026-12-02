package com.sparrowwallet.frigate.electrum;

import com.sparrowwallet.frigate.bitcoind.BitcoindClient;

import java.util.Collection;

/**
 * A snapshot of the Electrum server's state, for the stats log lines and the admin endpoint. Counts of events (notifications,
 * reconnects, timeouts) are cumulative for the life of the process; the log lines report their change.
 *
 * @param backendConfigured whether a backend Electrum server is configured
 * @param silentPaymentsSubscribesPaced the number of silent payments subscribes delayed by pacing
 * @param tipHeight the chain tip height, or null without a Bitcoin Core connection, as are indexHeight and mempoolSize
 */
public record ServerStats(int sessions, int distinctIps, long scriptHashSubscriptions, int silentPaymentsSubscriptions,
                          int notifierQueueDepth, long notificationsDelivered,
                          boolean backendConfigured, int backendSessions, int backendConnected, long backendReconnects, long backendTimeouts,
                          Integer tipHeight, Integer indexHeight, Integer mempoolSize, long silentPaymentsSubscribesPaced) {

    /**
     * @return the backend's state across sessions without counts: connected (for every session), partly disconnected or
     * disconnected (for every session), or null if no backend is configured
     */
    public String backendState() {
        if(!backendConfigured) {
            return null;
        }
        //with no sessions there is no backend connection to report on: this is reported as connected, as any other wording would reveal that
        //no client is connected
        return backendConnected == backendSessions ? "connected" : backendConnected == 0 ? "disconnected" : "partly disconnected";
    }

    public static ServerStats collect(Collection<RequestHandler> sessions, ConnectionGate connectionGate, boolean backendConfigured, BitcoindClient bitcoindClient) {
        int count = 0;
        int silentPaymentsSubscriptions = 0;
        int notifierQueueDepth = 0;
        int backendSessions = 0;
        int backendConnected = 0;
        for(RequestHandler session : sessions) {
            count++;
            silentPaymentsSubscriptions += session.getSilentPaymentsSubscriptionCount();
            notifierQueueDepth = Math.max(notifierQueueDepth, session.getNotifierQueueDepth());
            if(session.hasBackend()) {
                backendSessions++;
                if(session.isBackendConnected()) {
                    backendConnected++;
                }
            }
        }

        Integer tipHeight = null;
        Integer indexHeight = null;
        Integer mempoolSize = null;
        if(bitcoindClient != null && bitcoindClient.getTip() != null) {
            tipHeight = bitcoindClient.getTip().height();
            indexHeight = bitcoindClient.getIndexedHeight();
            mempoolSize = bitcoindClient.getMempoolSize();
        }

        return new ServerStats(count, connectionGate.getDistinctIpCount(), connectionGate.getSubscriptionCount(), silentPaymentsSubscriptions,
                notifierQueueDepth, ServerMetrics.getNotificationsDelivered(),
                backendConfigured, backendSessions, backendConnected, ServerMetrics.getBackendReconnects(), ServerMetrics.getBackendTimeouts(),
                tipHeight, indexHeight, mempoolSize, ServerMetrics.getSilentPaymentsSubscribesPaced());
    }
}
