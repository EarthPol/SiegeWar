package com.earthpol.siege.bridge.persistence;

import com.earthpol.siege.control.Protocol;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.UUID;
import java.util.concurrent.Callable;

/** Cancellation records metadata and refunds a confirmed reservation; it has no victory or political effects. */
public final class CancellationSettlement {
    private CancellationSettlement() { }
    public static UUID effectId(UUID owner, String name) {
        return UUID.nameUUIDFromBytes((owner + ":" + name).getBytes(StandardCharsets.UTF_8));
    }
    public static Protocol.SettlementReceipt settle(Protocol.Definition definition, Protocol.Cancellation cancellation,
                                                   EffectJournal journal, Callable<String> metadata,
                                                   Callable<String> refund) throws IOException {
        return settle(definition, cancellation, journal, metadata, false, refund);
    }

    public static Protocol.SettlementReceipt settle(Protocol.Definition definition, Protocol.Cancellation cancellation,
                                                    EffectJournal journal, Callable<String> metadata,
                                                    boolean accountUnavailable, Callable<String> refund) throws IOException {
        if (!cancellation.outcomeId().equals(Protocol.cancellationOutcomeId(definition.siegeId(), cancellation.cancellationId())))
            throw new IllegalArgumentException("Cancellation outcome differs from its siege identity");
        UUID outcome = cancellation.outcomeId();
        var receipts = new ArrayList<Protocol.EffectReceipt>();
        receipts.add(receipt(journal.apply(effectId(outcome, "cancel-metadata"), definition.siegeId(), EffectJournal.Kind.METADATA,
                definition.townId(), 0, metadata)));
        long reservedMinor = NativeSiegeTerms.reservationMinor(definition);
        if (reservedMinor > 0) {
            var payer = NativeSiegeTerms.payer(definition);
            var reservation = journal.ensure(effectId(definition.siegeId(), "reservation"), definition.siegeId(),
                    EffectJournal.Kind.RESERVATION, payer, reservedMinor);
            receipts.add(receipt(reservation));
            if (reservation.status() == EffectJournal.Status.APPLIED)
                receipts.add(receipt(journal.pay(effectId(outcome, "cancel-refund"), definition.siegeId(),
                        payer, reservedMinor, accountUnavailable, refund)));
        }
        boolean uncertain = receipts.stream().anyMatch(item -> item.status() == Protocol.EffectStatus.RECONCILIATION_REQUIRED);
        boolean applied = receipts.stream().allMatch(item -> item.status() == Protocol.EffectStatus.APPLIED);
        return new Protocol.SettlementReceipt(outcome, uncertain ? Protocol.SettlementStatus.RECONCILIATION_REQUIRED
                : applied ? Protocol.SettlementStatus.APPLIED : Protocol.SettlementStatus.PENDING, receipts,
                uncertain ? "Cancellation effect requires external evidence and will not be repeated" : "");
    }
    private static Protocol.EffectReceipt receipt(EffectJournal.Effect effect) {
        var status = switch (effect.status()) {
            case PENDING -> Protocol.EffectStatus.PENDING;
            case CALLING -> Protocol.EffectStatus.APPLYING;
            case APPLIED -> Protocol.EffectStatus.APPLIED;
            case RECONCILIATION_REQUIRED -> Protocol.EffectStatus.RECONCILIATION_REQUIRED;
        };
        return new Protocol.EffectReceipt(effect.effectId().toString(), effect.kind().name(), status, effect.detail());
    }
}
