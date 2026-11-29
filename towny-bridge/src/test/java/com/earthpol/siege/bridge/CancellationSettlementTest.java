package com.earthpol.siege.bridge;

import com.earthpol.siege.bridge.persistence.CancellationSettlement;
import com.earthpol.siege.bridge.persistence.EffectJournal;
import com.earthpol.siege.bridge.persistence.NativeSiegeTerms;
import com.earthpol.siege.bridge.persistence.TownyLifecycle;
import com.earthpol.siege.control.Protocol;
import com.earthpol.siege.runtime.core.SiegeEngine;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.jupiter.api.Assertions.*;

class CancellationSettlementTest {
    @TempDir Path directory;
    private final UUID siege=UUID.randomUUID(), nation=UUID.randomUUID(), defender=UUID.randomUUID();
    private Protocol.Definition definition() {
        return definition("test:politics", Map.of());
    }
    private Protocol.Definition definition(String provider, Map<String, String> metadata) {
        return definition(provider, metadata, 12345);
    }
    private Protocol.Definition definition(String provider, Map<String, String> metadata, long warChestMinor) {
        var bounds=new Protocol.Bounds(UUID.randomUUID(),-32,-64,-32,64,384,64);
        var snapshot=new Protocol.Snapshot(UUID.randomUUID(),"0".repeat(64),1,bounds,List.of(),0);
        var rules=new SiegeEngine.Rules(1000,1000,1,1,1,1,false,0,SiegeEngine.Aggregation.NET,1);
        return new Protocol.Definition(siege,UUID.randomUUID(),nation,defender,"Town","Nation","test:mode",snapshot,
                0,64,0,16,-.5,512,rules,warChestMinor,1000,false,provider,metadata);
    }
    private Protocol.Cancellation cancellation() {
        UUID id=UUID.randomUUID();
        return new Protocol.Cancellation(id,Protocol.cancellationOutcomeId(siege,id),"Administrator cancelled the siege",
                new Protocol.Actor("test-admin",true),1,1);
    }
    private void reserve(EffectJournal journal,Protocol.Definition definition) throws Exception {
        journal.apply(CancellationSettlement.effectId(siege,"reservation"),siege,EffectJournal.Kind.RESERVATION,
                NativeSiegeTerms.payer(definition),NativeSiegeTerms.reservationMinor(definition),()->"confirmed withdrawal");
    }
    @Test void nativeRevoltCancellationRefundsTheRevoltingTown() throws Exception {
        var terms = new NativeSiegeTerms(2155, 0, NativeSiegeTerms.Base.REVOLT);
        var definition = definition(NativeSiegeTerms.PROVIDER, terms.freeze(Map.of()), 0);
        var cancellation = cancellation();
        try (var journal = new EffectJournal(directory)) {
            reserve(journal, definition);
            var receipt = CancellationSettlement.settle(definition, cancellation, journal, () -> "cancel audit", () -> "confirmed refund");
            var refund = journal.get(CancellationSettlement.effectId(cancellation.outcomeId(), "cancel-refund"));
            assertEquals(Protocol.SettlementStatus.APPLIED, receipt.status());
            assertEquals(definition.townId(), refund.accountId());
            assertEquals(2155, refund.minorUnits());
        }
    }
    @Test void nativeCancellationRefundsTheWholeReservationIncludingUpfrontFee() throws Exception {
        var terms = new NativeSiegeTerms(2155, 12345);
        var definition = definition(NativeSiegeTerms.PROVIDER, terms.freeze(Map.of()));
        var cancellation = cancellation();
        try (var journal = new EffectJournal(directory)) {
            reserve(journal, definition);
            var receipt = CancellationSettlement.settle(definition, cancellation, journal, () -> "cancel audit", () -> "confirmed refund");
            assertEquals(Protocol.SettlementStatus.APPLIED, receipt.status());
            assertEquals(14500, journal.get(CancellationSettlement.effectId(cancellation.outcomeId(), "cancel-refund")).minorUnits());
            assertEquals(12345, definition.warChestMinor());
        }
    }
    @Test void confirmedReservationRefundsExactlyOnceAcrossDuplicateSettlementAndRestart() throws Exception {
        var definition=definition();var cancellation=cancellation();var refunds=new AtomicInteger();var metadata=new AtomicInteger();
        for(int attempt=0;attempt<2;attempt++)try(var journal=new EffectJournal(directory)) {
            reserve(journal,definition);
            for(int duplicate=0;duplicate<2;duplicate++) {
                var result=CancellationSettlement.settle(definition,cancellation,journal,
                        ()->{metadata.incrementAndGet();return "cancel audit";},()->{refunds.incrementAndGet();return "refund transaction";});
                assertEquals(Protocol.SettlementStatus.APPLIED,result.status());
                assertEquals(cancellation.outcomeId(),result.outcomeId());
            }
            assertEquals(3,journal.all().size());
            assertTrue(journal.all().stream().noneMatch(effect->effect.kind()==EffectJournal.Kind.POLITICAL));
            var refund=journal.get(CancellationSettlement.effectId(cancellation.outcomeId(),"cancel-refund"));
            assertEquals(nation,refund.accountId());assertEquals(12345,refund.minorUnits());
        }
        assertEquals(1,refunds.get());assertEquals(1,metadata.get());
    }
    @Test void uncertainReservationNeverManufacturesARefund() throws Exception {
        var definition=definition();var cancellation=cancellation();var refunds=new AtomicInteger();
        UUID reservation=CancellationSettlement.effectId(siege,"reservation");
        try(var journal=new EffectJournal(directory)) {
            journal.ensure(reservation,siege,EffectJournal.Kind.RESERVATION,nation,12345);journal.begin(reservation);
        }
        try(var journal=new EffectJournal(directory)) {
            var result=CancellationSettlement.settle(definition,cancellation,journal,()->"cancel audit",()->{refunds.incrementAndGet();return "wrong";});
            assertEquals(Protocol.SettlementStatus.RECONCILIATION_REQUIRED,result.status());
            assertEquals(0,refunds.get());assertEquals(2,journal.all().size());
        }
    }
    @Test void ambiguousRefundIsHeldAndNeverRepeatedAfterRestart() throws Exception {
        var definition=definition();var cancellation=cancellation();var calls=new AtomicInteger();
        for(int attempt=0;attempt<2;attempt++)try(var journal=new EffectJournal(directory)) {
            reserve(journal,definition);
            var result=CancellationSettlement.settle(definition,cancellation,journal,()->"cancel audit",()->{
                calls.incrementAndGet();throw new java.io.IOException("Provider response was lost");
            });
            assertEquals(Protocol.SettlementStatus.RECONCILIATION_REQUIRED,result.status());
        }
        assertEquals(1,calls.get());
    }
    @Test void lifecycleCancellationMatchesTheFrozenPartiesAndKeepsAcceptedDecisions() {
        var definition = definition();
        var loss = new TownyLifecycle.Loss(TownyLifecycle.Kind.NATION_DELETED, defender);
        assertTrue(loss.affects(definition));
        assertFalse(new TownyLifecycle.Loss(TownyLifecycle.Kind.NATION_DELETED, UUID.randomUUID()).affects(definition));
        assertTrue(new TownyLifecycle.Loss(TownyLifecycle.Kind.TOWN_RUINED, definition.townId()).affects(definition));
        var request = loss.cancellation(definition);
        assertEquals(TownyLifecycle.cancellationId(siege), request.commandId());
        assertEquals("towny-lifecycle", request.actor().id());
        assertTrue(Protocol.body(request, Protocol.Cancel.class).reason().contains(defender.toString()));
        assertTrue(TownyLifecycle.mayCancel(new Protocol.SiegeView(definition, null, null, 0, Protocol.Lifecycle.DECLARED,
                0, null, List.of(), null, null)));
        var whiteBanner = new Protocol.VictoryDecision(UUID.randomUUID(), Protocol.VictoryReason.DEFENDER_SURRENDER,
                SiegeEngine.Side.ATTACKERS, null, null, new Protocol.Actor("test", false), 1);
        assertFalse(TownyLifecycle.mayCancel(new Protocol.SiegeView(definition, "r", "w", 1, Protocol.Lifecycle.ACTIVE,
                1, null, List.of(), null, null, null, null, null, whiteBanner, null)));
    }
    @Test void deletedOriginalPayeeLeavesAnAuditableUnclaimedRefundWithoutDepositing() throws Exception {
        var definition = definition();
        var cancellation = cancellation();
        var refundId = CancellationSettlement.effectId(cancellation.outcomeId(), "cancel-refund");
        var calls = new AtomicInteger();
        for (int attempt = 0; attempt < 2; attempt++) try (var journal = new EffectJournal(directory)) {
            reserve(journal, definition);
            var result = CancellationSettlement.settle(definition, cancellation, journal, () -> "cancel audit", attempt == 0, () -> {
                calls.incrementAndGet();
                return "wrong";
            });
            assertEquals(Protocol.SettlementStatus.APPLIED, result.status());
            assertEquals(EffectJournal.Kind.UNCLAIMED_PAYMENT, journal.get(refundId).kind());
            assertEquals(nation, journal.get(refundId).accountId());
            assertEquals(12345, journal.get(refundId).minorUnits());
        }
        assertEquals(0, calls.get());
    }
    @Test void deletingThePayeeDoesNotResolveAnAmbiguousPriorRefund() throws Exception {
        var definition = definition();
        var cancellation = cancellation();
        var refundId = CancellationSettlement.effectId(cancellation.outcomeId(), "cancel-refund");
        try (var journal = new EffectJournal(directory)) {
            reserve(journal, definition);
            journal.ensure(refundId, siege, EffectJournal.Kind.PAYOUT, nation, 12345);
            journal.begin(refundId);
        }
        try (var journal = new EffectJournal(directory)) {
            var result = CancellationSettlement.settle(definition, cancellation, journal, () -> "cancel audit", true,
                    () -> { throw new AssertionError("Ambiguous payout must not be attempted"); });
            assertEquals(Protocol.SettlementStatus.RECONCILIATION_REQUIRED, result.status());
            assertEquals(EffectJournal.Kind.PAYOUT, journal.get(refundId).kind());
        }
    }
}
