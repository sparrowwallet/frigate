package com.sparrowwallet.frigate.electrum;

import java.util.List;
import java.util.function.BooleanSupplier;

/**
 * @param cancelled whether the scan that produced this notification has been cancelled, by a re-subscribe, an unsubscribe or a reorg, in which
 *                  case the notification must not be recorded against the subscription
 */
public record SilentPaymentsNotification(SilentPaymentsSubscription subscription, double progress, List<SilentPaymentsTxEntry> history, BooleanSupplier cancelled) {
    public SilentPaymentsNotification(SilentPaymentsSubscription subscription, double progress, List<SilentPaymentsTxEntry> history) {
        this(subscription, progress, history, () -> false);
    }

    public boolean isCancelled() {
        return cancelled.getAsBoolean();
    }
}
