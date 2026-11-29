package com.earthpol.siege.transfer.paper;

import com.earthpol.siege.custody.Custody;

/** Compact coordinator views can release instance dependency only after the escrow ownership commit. */
final class ClosureEscrow {
    private ClosureEscrow() { }

    static boolean secured(Custody.View view) {
        var transfer = view.transfer();
        if (transfer == null || transfer.reason() != Custody.Reason.CLOSURE_RETURN
                || transfer.source().kind() != Custody.Kind.WORKER || transfer.destination().kind() != Custody.Kind.TOWNY
                || !transfer.receipts().containsKey(Custody.Phase.SOURCE_FROZEN)
                || !transfer.receipts().containsKey(Custody.Phase.ESCROWED)) return false;
        return switch (transfer.phase()) {
            case ESCROWED, DESTINATION_STAGED -> view.owner().equals(Custody.Backend.escrow(transfer.source()))
                    && view.ownershipEpoch() == transfer.sourceEpoch() + 1;
            case OWNERSHIP_COMMITTED, ACTIVATED, COMPLETE -> view.owner().equals(transfer.destination())
                    && view.ownershipEpoch() == transfer.destinationEpoch();
            default -> false;
        };
    }
}
