package com.earthpol.siege.transfer.paper;

import com.earthpol.siege.custody.Custody;

import java.util.UUID;

/** Completion never admits a new participant; it drains only existing ownership and authorized handoffs. */
final class ClosingReturns {
    private ClosingReturns() { }

    static boolean belongs(Custody.View view,String workerId,UUID siegeId) {
        return owns(view.owner(),workerId,siegeId) || view.transfer()!=null
                && (owns(view.transfer().source(),workerId,siegeId) || owns(view.transfer().destination(),workerId,siegeId));
    }

    static boolean receiving(Custody.View view,String workerId,UUID siegeId) {
        if(view==null || view.transfer()==null)return false;
        var transfer=view.transfer();
        return transfer.reason()==Custody.Reason.ENTRY && siegeId.equals(transfer.siegeId())
                && transfer.source().kind()==Custody.Kind.TOWNY && owns(transfer.destination(),workerId,siegeId)
                && switch(transfer.phase()) {
                    case ESCROWED,DESTINATION_STAGED,OWNERSHIP_COMMITTED,ACTIVATED -> true;
                    default -> false;
                };
    }

    private static boolean owns(Custody.Backend backend,String workerId,UUID siegeId) {
        return backend!=null && backend.kind()==Custody.Kind.WORKER && workerId.equals(backend.workerId())
                && siegeId.equals(backend.siegeId());
    }
}
