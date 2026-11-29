package com.earthpol.siege.coordinator;

import com.earthpol.siege.control.Protocol;
import com.earthpol.siege.custody.Custody;
import com.earthpol.siege.runtime.core.SiegeEngine;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class CompletionStateTest {
    private static final Protocol.Actor ACTOR = new Protocol.Actor("completion-test", true);
    private static final ControlAuth.Principal TOWNY = new ControlAuth.Principal(ControlAuth.Role.TOWNY, null, null);
    private static final ControlAuth.Principal WORKER = new ControlAuth.Principal(ControlAuth.Role.WORKER, "eu-1", "eu");
    @TempDir Path directory;

    @Test void acceptedSurrenderRequiresItsAcknowledgedWorkerAndRealFinalBattle() throws Exception {
        try (Fixture fixture = new Fixture()) {
            var intent = new Protocol.DecideVictory(Protocol.VictoryReason.DEFENDER_SURRENDER, SiegeEngine.Side.ATTACKERS, null, null);
            assertFalse(fixture.call(WORKER, "DECIDE", intent).accepted());
            var actor = Protocol.Actor.system(UUID.randomUUID().toString());
            var request = Protocol.request(UUID.randomUUID(), "DECIDE", fixture.siege, -1, actor, intent);
            assertTrue(fixture.state.handle(TOWNY, request).accepted());
            assertTrue(fixture.state.handle(TOWNY, request).accepted());
            assertEquals(request.commandId(), fixture.view().victoryDecision().decisionId());
            assertNull(fixture.view().terminalResult());
            assertFalse(fixture.call(TOWNY, "CANCEL", new Protocol.Cancel("Different result")).accepted());
            var command = fixture.commands().getFirst();
            var plan = new SiegeEngine.BattlePlan(UUID.randomUUID(), 1000, 2000);
            assertTrue(fixture.call(TOWNY, "AUTHORIZE", new Protocol.BattleAuthorization(plan, List.of())).accepted());
            fixture.engine.decideVictory(intent.winner(), false);
            fixture.engine.authorize(plan, List.of());
            fixture.engine.tick(1000, List.of());
            fixture.engine.tick(2000, List.of());
            var report = new Protocol.WorkerReport(1, Protocol.RuntimeStatus.RETURN_ONLY, null, fixture.engine.snapshot());
            var victory = new Protocol.VictoryReport(request.commandId(), report);
            assertFalse(fixture.call(WORKER, "REPORT_DECISION", victory).accepted());
            assertTrue(fixture.ack(command, 1, true).accepted());
            assertFalse(fixture.call(WORKER, "REPORT", report).accepted());
            assertFalse(fixture.call(WORKER, "REPORT_DECISION", new Protocol.VictoryReport(UUID.randomUUID(), report)).accepted());
            assertTrue(fixture.call(WORKER, "REPORT_DECISION", victory).accepted());
            assertTrue(fixture.call(WORKER, "REPORT_DECISION", victory).accepted());
            assertEquals(SiegeEngine.Side.ATTACKERS, fixture.view().terminalResult().winner());
            assertEquals(1, fixture.view().terminalResult().battlesCompleted());
            assertEquals(fixture.view().results().getLast(), fixture.view().terminalResult());
        }
    }

    @Test void replaceExpiredRoundOnlyAfterDurableNeverStartedProof() throws Exception {
        UUID siege;
        var expired = new SiegeEngine.BattlePlan(UUID.randomUUID(), 1_000, 2_000);
        var replacement = new SiegeEngine.BattlePlan(UUID.randomUUID(), 3_000, 4_000);
        var retry = new Protocol.BattleAuthorization(replacement, List.of());
        SiegeEngine restored;
        try (Fixture fixture = new Fixture()) {
            siege = fixture.siege;
            assertTrue(fixture.call(TOWNY, "AUTHORIZE", new Protocol.BattleAuthorization(expired, List.of())).accepted());
            assertEquals("CONFLICT", fixture.call(TOWNY, "AUTHORIZE", retry).code());
            assertTrue(fixture.ack(fixture.commands().getFirst(), 1, true).accepted());
            fixture.engine.authorize(expired, List.of());
            fixture.engine.tick(expired.endsAtMillis(), List.of());
            var report = new Protocol.WorkerReport(1, Protocol.RuntimeStatus.READY, null, fixture.engine.snapshot());
            assertTrue(fixture.call(WORKER, "REPORT", report).accepted());
            assertTrue(fixture.view().runtimeState().missedBattle());
            assertTrue(fixture.view().results().isEmpty());
            restored = SiegeEngine.restore(fixture.engine.snapshot());
        }
        try (Fixture fixture = new Fixture(siege)) {
            assertTrue(fixture.call(TOWNY, "AUTHORIZE", retry).accepted());
            assertTrue(fixture.ack(fixture.commands().getFirst(), 1, true).accepted());
            restored.authorize(replacement, List.of());
            restored.tick(replacement.startsAtMillis(), List.of());
            restored.tick(replacement.endsAtMillis(), List.of());
            var report = new Protocol.WorkerReport(1, Protocol.RuntimeStatus.RETURN_ONLY, null, restored.snapshot());
            assertTrue(fixture.call(WORKER, "REPORT", report).accepted());
            assertEquals(List.of(replacement.battleId()),
                    fixture.view().results().stream().map(SiegeEngine.Result::battleId).toList());
            assertEquals(1, fixture.view().terminalResult().battlesCompleted());
        }
    }

    @Test void anAlreadyStartedRoundCannotBeReclassifiedAsMissed() throws Exception {
        try (Fixture fixture = new Fixture()) {
            var plan = new SiegeEngine.BattlePlan(UUID.randomUUID(), 1_000, 2_000);
            assertTrue(fixture.call(TOWNY, "AUTHORIZE", new Protocol.BattleAuthorization(plan, List.of())).accepted());
            fixture.engine.authorize(plan, List.of());
            var waiting = SiegeEngine.restore(fixture.engine.snapshot());
            fixture.engine.tick(plan.startsAtMillis(), List.of());
            assertTrue(fixture.call(WORKER, "REPORT",
                    new Protocol.WorkerReport(1, Protocol.RuntimeStatus.ACTIVE, null, fixture.engine.snapshot())).accepted());
            waiting.tick(999, List.of());
            waiting.tick(plan.endsAtMillis(), List.of());
            var invalid = fixture.call(WORKER, "REPORT",
                    new Protocol.WorkerReport(1, Protocol.RuntimeStatus.READY, null, waiting.snapshot()));
            assertEquals("INVALID", invalid.code());
            assertEquals(SiegeEngine.Phase.BATTLE, fixture.view().runtimeState().phase());
        }
    }

    @Test void customVictoryBeforeAssignmentSettlesWithNoSyntheticBattleHistory() throws Exception {
        try (Fixture fixture = new Fixture(false)) {
            var intent = new Protocol.DecideVictory(Protocol.VictoryReason.CUSTOM, SiegeEngine.Side.NONE, "test:draw", "Draw");
            var request = Protocol.request(UUID.randomUUID(), "DECIDE", fixture.siege, -1, ACTOR, intent);
            assertTrue(fixture.state.handle(TOWNY, request).accepted());
            var view = fixture.view();
            assertEquals(Protocol.Lifecycle.OUTCOME_RECORDED, view.lifecycle());
            assertTrue(view.results().isEmpty());
            assertEquals(0, view.terminalResult().battlesCompleted());
            assertEquals(request.commandId(), view.terminalResult().resultId());
            assertEquals(SiegeEngine.Side.NONE, view.terminalResult().winner());
            assertTrue(fixture.commands().isEmpty());
            fixture.settle();
            assertEquals(Protocol.Lifecycle.CLOSED, fixture.view().lifecycle());
        }
    }

    @Test void earlyAssignedVictoryRetainsWorkerCustodyBlockers() throws Exception {
        try (Fixture fixture = new Fixture()) {
            UUID player = UUID.randomUUID();
            fixture.enter(player);
            var intent = new Protocol.DecideVictory(Protocol.VictoryReason.CUSTOM, SiegeEngine.Side.DEFENDERS, "test:end", "Fortress secured");
            assertTrue(fixture.call(TOWNY, "DECIDE", intent).accepted());
            var decision = fixture.view().victoryDecision();
            var command = fixture.commands().getFirst();
            assertTrue(fixture.ack(command, 1, true).accepted());
            fixture.engine.decideVictory(intent.winner(), true);
            var report = new Protocol.WorkerReport(1, Protocol.RuntimeStatus.RETURN_ONLY, null, fixture.engine.snapshot());
            assertTrue(fixture.call(WORKER, "REPORT_DECISION", new Protocol.VictoryReport(decision.decisionId(), report)).accepted());
            assertNull(fixture.view().runtimeState().battle());
            assertTrue(fixture.view().results().isEmpty());
            assertEquals(SiegeEngine.Side.DEFENDERS, fixture.view().terminalResult().winner());
            fixture.settle();
            assertEquals("CUSTODY_PENDING", fixture.cleanup().code());
        }
    }

    @Test void custodyPhasesAndRecoveryDoNotWaitForTheUnrelatedGameplayWriter() throws Exception {
        try(Fixture fixture=new Fixture()) {
            UUID player=UUID.randomUUID();fixture.enter(player);
            UUID transfer=UUID.randomUUID();
            var intent=new Custody.Begin(transfer,player,fixture.siege,Custody.Reason.RETURN,1,1,null,false,null);
            assertTrue(fixture.call(WORKER,"CUSTODY_BEGIN",intent).accepted());
            Path ledger=directory.resolve("data/ledger/094d4b24-5b4a-41d2-a2c5-4a5c712c1bb8.json");
            byte[] before=Files.readAllBytes(ledger);
            var executor=java.util.concurrent.Executors.newSingleThreadExecutor();
            java.util.concurrent.Future<Protocol.Response> serializedBegin;
            try {
                synchronized(fixture.state) {
                    var completed=executor.submit(()-> {
                        assertTrue(fixture.call(WORKER,"CUSTODY_GET",new Custody.Player(player)).accepted());
                        assertTrue(fixture.call(WORKER,"CUSTODY_POLL",null).accepted());
                        fixture.capability(WORKER,true,List.of("paper-core"));
                        assertTrue(fixture.call(WORKER,"CUSTODY_RECONCILE",new Custody.Evidence(player,transfer,"Observed test hold")).accepted());
                        var prepared=fixture.call(TOWNY,"CUSTODY_RECOVERY_PREPARE",new Custody.RecoveryRequest(player,transfer,1));
                        assertTrue(prepared.accepted(),prepared.message());
                        var plan=Protocol.read(prepared,Custody.RecoveryInspection.class).plan();
                        var backend=new Custody.Backend(Custody.Kind.WORKER,"eu-1",fixture.siege,1);
                        String fingerprint=Protocol.fingerprint(fixture.payload());
                        var proof=new Custody.RecoveryProof(plan.planId(),player,transfer,1,backend,true,"EXPORT_READY",
                                "test-journal","test-native-receipt",fingerprint,fingerprint,null,"Exact test image",System.currentTimeMillis());
                        assertTrue(fixture.call(WORKER,"CUSTODY_RECOVERY_PROVE",proof).accepted());
                        assertTrue(fixture.call(TOWNY,"CUSTODY_RECOVERY_COMMIT",new Custody.RecoveryCommit(player,transfer,1,plan.planId())).accepted());
                        fixture.advance(WORKER,transfer,player,1,Custody.Phase.SOURCE_FROZEN,"source-save",fixture.payload());
                        return fixture.custody(player);
                    });
                    assertEquals(Custody.Phase.SOURCE_FROZEN,completed.get(2,java.util.concurrent.TimeUnit.SECONDS).transfer().phase());
                    assertArrayEquals(before,Files.readAllBytes(ledger),"Inventory phases write only their own custody ledger");
                    var entered=new java.util.concurrent.CountDownLatch(1);
                    serializedBegin=executor.submit(()-> {entered.countDown();return fixture.call(WORKER,"CUSTODY_BEGIN",intent);});
                    assertTrue(entered.await(1,java.util.concurrent.TimeUnit.SECONDS));
                    assertFalse(serializedBegin.isDone(),"BEGIN still serializes assignment/grant validation with gameplay mutations");
                }
                assertTrue(serializedBegin.get(2,java.util.concurrent.TimeUnit.SECONDS).accepted());
            } finally {executor.shutdownNow();}
        }
    }

    @Test void expectedPendingCleanupDoesNotRewriteHistoryAndItsRetryCanBecomeADurablePermit() throws Exception {
        Protocol.Request request; Protocol.Response accepted; UUID siege;
        Path ledger=directory.resolve("data/ledger/094d4b24-5b4a-41d2-a2c5-4a5c712c1bb8.json");
        try(Fixture fixture=new Fixture()) {
            siege=fixture.siege;
            UUID player=UUID.randomUUID();fixture.enter(player);fixture.terminal();
            request=Protocol.request(UUID.randomUUID(),"CLEANUP_REQUEST",siege,-1,ACTOR,new Protocol.CleanupRequest(1));
            byte[] before=Files.readAllBytes(ledger);var modified=Files.getLastModifiedTime(ledger);
            long revision=fixture.view().revision();int receipts=receiptCount(before);
            for(int attempt=0;attempt<5;attempt++) {
                Protocol.Request poll=attempt==0?request:Protocol.request(UUID.randomUUID(),"CLEANUP_REQUEST",siege,-1,ACTOR,new Protocol.CleanupRequest(1));
                assertEquals("SETTLEMENT_PENDING",fixture.state.handle(WORKER,poll).code());
            }
            assertArrayEquals(before,Files.readAllBytes(ledger));assertEquals(modified,Files.getLastModifiedTime(ledger));
            assertEquals(revision,fixture.view().revision());assertEquals(receipts,receiptCount(Files.readAllBytes(ledger)));
            fixture.settle();
            before=Files.readAllBytes(ledger);modified=Files.getLastModifiedTime(ledger);revision=fixture.view().revision();receipts=receiptCount(before);
            for(int attempt=0;attempt<5;attempt++)assertEquals("CUSTODY_PENDING",fixture.cleanup().code());
            assertArrayEquals(before,Files.readAllBytes(ledger));assertEquals(modified,Files.getLastModifiedTime(ledger));
            assertEquals(revision,fixture.view().revision());assertEquals(receipts,receiptCount(Files.readAllBytes(ledger)));
            UUID returned=UUID.randomUUID();
            assertTrue(fixture.call(WORKER,"CUSTODY_BEGIN",new Custody.Begin(returned,player,siege,Custody.Reason.RETURN,1,1,null,false,null)).accepted());
            fixture.finish(WORKER,TOWNY,returned,player,1,true);
            accepted=fixture.state.handle(WORKER,request);
            assertTrue(accepted.accepted(),accepted.message());
            assertEquals(Protocol.CleanupStatus.DELETION_PENDING,fixture.view().cleanupStatus());
            var command=fixture.commands().stream().filter(value->value.commandId().equals(request.commandId())).findFirst().orElseThrow();
            byte[] committed=Files.readAllBytes(ledger);
            assertEquals(accepted,fixture.state.handle(WORKER,request));assertArrayEquals(committed,Files.readAllBytes(ledger));
            assertTrue(fixture.ack(command,1,true).accepted());
            assertEquals(Protocol.CleanupStatus.DELETED,fixture.view().cleanupStatus());
            assertEquals(accepted,fixture.state.handle(WORKER,request),"Accepted receipt replay precedes changing readiness");
        }
        byte[] committed=Files.readAllBytes(ledger);
        try(Fixture restarted=new Fixture(siege)) {
            assertEquals(accepted,restarted.state.handle(WORKER,request));assertArrayEquals(committed,Files.readAllBytes(ledger));
        }
    }

    private static int receiptCount(byte[] bytes) {
        var envelope=Protocol.JSON.fromJson(new String(bytes,StandardCharsets.UTF_8),com.google.gson.JsonObject.class);
        var payload=Base64.getDecoder().decode(envelope.get("payload").getAsString());
        return Protocol.JSON.fromJson(new String(payload,StandardCharsets.UTF_8),com.google.gson.JsonObject.class).getAsJsonObject("receipts").size();
    }

    @Test void cancellationRaceRetainsTheRealTerminalCheckpointUntilExplicitAdministratorRecovery() throws Exception {
        UUID siege; Protocol.Cancellation audit; SiegeEngine.State actual;
        try (Fixture fixture = new Fixture()) {
            siege = fixture.siege;
            var plan = new SiegeEngine.BattlePlan(UUID.randomUUID(), 1_000, 2_000);
            assertTrue(fixture.call(TOWNY, "AUTHORIZE", new Protocol.BattleAuthorization(plan, List.of())).accepted());
            fixture.engine.authorize(plan, List.of()); fixture.engine.tick(1_000, List.of()); fixture.engine.tick(2_000, List.of());
            actual = fixture.engine.snapshot();
            assertTrue(fixture.call(TOWNY, "CANCEL", new Protocol.Cancel("Cancellation raced worker completion")).accepted());
            audit = fixture.view().cancellation();
            assertTrue(fixture.call(WORKER, "REPORT", new Protocol.WorkerReport(1, Protocol.RuntimeStatus.RETURN_ONLY, null, actual)).accepted());
            var held = fixture.view();
            assertEquals(Protocol.Lifecycle.RECOVERY_REQUIRED, held.lifecycle());
            assertEquals(actual, held.runtimeState()); assertEquals(actual.results(), held.results());
            assertEquals(audit, held.cancellation()); assertNull(held.settlement()); assertNotNull(held.error());
            assertEquals("SETTLEMENT_PENDING", fixture.cleanup().code());
            assertFalse(fixture.call(TOWNY, "SETTLEMENT", new Protocol.SettlementReceipt(audit.outcomeId(),
                    Protocol.SettlementStatus.APPLIED, List.of(), null)).accepted(), "Cancellation refund cannot settle the held real result");
            var changed = Protocol.JSON.toJsonTree(actual).getAsJsonObject();
            changed.addProperty("revision", actual.revision() + 1); changed.addProperty("attackerPoints", 999);
            var replacement = Protocol.JSON.fromJson(changed, SiegeEngine.State.class);
            assertFalse(fixture.call(WORKER, "REPORT", new Protocol.WorkerReport(1, Protocol.RuntimeStatus.RETURN_ONLY, null, replacement)).accepted());
            assertEquals(actual, fixture.view().runtimeState());
            assertTrue(fixture.call(TOWNY, "CANCEL", new Protocol.Cancel(audit.reason())).accepted());
            assertEquals(Protocol.Lifecycle.RECOVERY_REQUIRED, fixture.view().lifecycle());
        }
        try (Fixture restarted = new Fixture(siege)) {
            assertEquals(actual, restarted.view().runtimeState()); assertNull(restarted.view().settlement());
            var unauthorized = Protocol.request(UUID.randomUUID(), "RECOVER", siege, -1,
                    new Protocol.Actor("ordinary-player", false), null);
            assertFalse(restarted.state.handle(TOWNY, unauthorized).accepted());
            Protocol.Request recover = Protocol.request(UUID.randomUUID(), "RECOVER", siege, restarted.view().revision(), ACTOR, null);
            Protocol.Response accepted = restarted.state.handle(TOWNY, recover);
            assertTrue(accepted.accepted(), accepted.message()); assertEquals(accepted, restarted.state.handle(TOWNY, recover));
            var recorded = restarted.view();
            assertEquals(Protocol.Lifecycle.OUTCOME_RECORDED, recorded.lifecycle()); assertEquals(actual, recorded.runtimeState());
            assertEquals(audit, recorded.cancellation()); assertNull(recorded.runtimeState().cancellationId());
            UUID outcome = Protocol.outcomeId(siege, actual.results().getLast().resultId());
            assertEquals(outcome, recorded.settlement().outcomeId()); assertNotEquals(audit.outcomeId(), outcome);
            assertTrue(restarted.commands().isEmpty(), "Accepting retained terminal evidence does not resume worker gameplay");
            restarted.settle();
            Protocol.SettlementReceipt applied = restarted.view().settlement();
            assertTrue(restarted.call(TOWNY, "RECOVER", null).accepted()); assertEquals(applied, restarted.view().settlement());
            assertTrue(restarted.call(TOWNY, "CANCEL", new Protocol.Cancel(audit.reason())).accepted());
            assertEquals(applied, restarted.view().settlement());
            assertFalse(restarted.call(TOWNY, "CANCEL", new Protocol.Cancel("Recast this winner as cancellation")).accepted());
        }
    }

    @Test void cancellationClosesAdmissionImmediatelyAndOnlyItsWorkerCanSealTheOutcome() throws Exception {
        try (Fixture fixture = new Fixture()) {
            UUID player = UUID.randomUUID(); fixture.enter(player);
            Protocol.Response accepted = fixture.call(TOWNY, "CANCEL", new Protocol.Cancel("Administrator ended the siege"));
            assertTrue(accepted.accepted(), accepted.message());
            Protocol.SiegeView cancelling = fixture.view();
            Protocol.Cancellation cancellation = cancelling.cancellation();
            assertEquals(Protocol.Lifecycle.CANCEL_REQUESTED, cancelling.lifecycle());
            assertNull(cancelling.settlement());
            assertEquals(ACTOR, cancellation.actor());
            assertEquals(Protocol.cancellationOutcomeId(fixture.siege, cancellation.cancellationId()), cancellation.outcomeId());
            assertTrue(fixture.call(TOWNY, "CANCEL", new Protocol.Cancel(cancellation.reason())).accepted());
            assertEquals(cancellation, fixture.view().cancellation());
            assertEquals(1, fixture.commands().size());
            Protocol.WorkerCommand command = fixture.commands().getFirst();
            assertEquals("CANCEL", command.type());
            assertEquals(fixture.siege, command.body(Protocol.CancellationCommand.class).assignment().definition().siegeId());
            assertFalse(fixture.call(TOWNY, "AUTHORIZE", new Protocol.BattleAuthorization(
                    new SiegeEngine.BattlePlan(UUID.randomUUID(), 1_000, 2_000), List.of())).accepted());
            assertEquals("CANCELLING", fixture.call(WORKER, "REPORT", new Protocol.WorkerReport(1,
                    Protocol.RuntimeStatus.READY, null, fixture.engine.snapshot())).code());
            assertEquals("SETTLEMENT_PENDING", fixture.cleanup().code());
            assertFalse(fixture.ack(command, 2, true).accepted());
            assertTrue(fixture.ack(command, 1, true).accepted());
            fixture.engine.cancel(cancellation.cancellationId());
            assertTrue(fixture.call(WORKER, "REPORT", new Protocol.WorkerReport(1,
                    Protocol.RuntimeStatus.RETURN_ONLY, null, fixture.engine.snapshot())).accepted());
            Protocol.SiegeView sealed = fixture.view();
            assertEquals(Protocol.Lifecycle.OUTCOME_RECORDED, sealed.lifecycle());
            assertEquals(cancellation.outcomeId(), sealed.settlement().outcomeId());
            assertTrue(sealed.results().isEmpty(), "Cancellation creates no winner or synthetic battle result");
            fixture.settle();
            assertEquals("CUSTODY_PENDING", fixture.cleanup().code());
            assertTrue(fixture.beginClosure(UUID.randomUUID(), player).accepted(), "Accepted cancellation drains real custody normally");
            assertFalse(fixture.call(TOWNY, "CANCEL", new Protocol.Cancel("Different cancellation audit")).accepted());
        }
    }

    @Test void undeployedCancellationClosesOnlyAfterSettlementAndCannotReassignOrReplaceCompletedOutcomes() throws Exception {
        UUID siege; Protocol.Cancellation cancellation;
        try (Fixture fixture = new Fixture(false)) {
            siege = fixture.siege;
            assertEquals(Protocol.Lifecycle.DECLARED, fixture.view().lifecycle());
            var unauthorized = Protocol.request(UUID.randomUUID(), "CANCEL", siege, -1,
                    new Protocol.Actor("ordinary-player", false), new Protocol.Cancel("Not authorized"));
            assertFalse(fixture.state.handle(TOWNY, unauthorized).accepted());
            assertFalse(fixture.call(WORKER, "CANCEL", new Protocol.Cancel("Worker cannot cancel")).accepted());
            var request = Protocol.request(UUID.randomUUID(), "CANCEL", siege, fixture.view().revision(), ACTOR,
                    new Protocol.Cancel("Declaration withdrawn before deployment"));
            Protocol.Response accepted = fixture.state.handle(TOWNY, request);
            assertTrue(accepted.accepted()); assertEquals(accepted, fixture.state.handle(TOWNY, request));
            cancellation = fixture.view().cancellation();
            assertEquals(Protocol.Lifecycle.OUTCOME_RECORDED, fixture.view().lifecycle());
            assertEquals(Protocol.CleanupStatus.DRAINING, fixture.view().cleanupStatus());
            assertTrue(fixture.commands().isEmpty());
            assertFalse(fixture.call(TOWNY, "REGION", new Protocol.RegionChoice("eu")).accepted());
            fixture.settle();
            assertEquals(Protocol.Lifecycle.CLOSED, fixture.view().lifecycle());
            assertEquals(Protocol.CleanupStatus.DELETED, fixture.view().cleanupStatus());
        }
        try (Fixture restarted = new Fixture(siege)) {
            assertEquals(cancellation, restarted.view().cancellation());
            assertTrue(restarted.call(TOWNY, "CANCEL", new Protocol.Cancel(cancellation.reason())).accepted());
            assertEquals(Protocol.Lifecycle.CLOSED, restarted.view().lifecycle());
        }
        try (Fixture completed = new Fixture()) {
            completed.terminal();
            assertFalse(completed.call(TOWNY, "CANCEL", new Protocol.Cancel("Cannot replace a battle result")).accepted());
            assertNull(completed.view().cancellation());
        }
    }

    @Test void cancellationSupersedesUnreceivedOrFailedProvisioningAndRetriesTheSameAudit() throws Exception {
        for (boolean failed : List.of(false, true)) try (Fixture fixture = new Fixture(false)) {
            assertTrue(fixture.call(TOWNY, "REGION", new Protocol.RegionChoice("eu")).accepted());
            Protocol.WorkerCommand provision = fixture.commands().getFirst();
            if (failed) assertTrue(fixture.ack(provision, 1, false).accepted());
            assertTrue(fixture.call(TOWNY, "CANCEL", new Protocol.Cancel("No battlefield deployment needed")).accepted());
            Protocol.Cancellation audit = fixture.view().cancellation();
            Protocol.WorkerCommand first = fixture.commands().getFirst();
            assertEquals("CANCEL", first.type()); assertEquals(1, fixture.commands().size());
            assertEquals(1, first.body(Protocol.CancellationCommand.class).assignment().epoch());
            assertTrue(fixture.ack(first, 1, false).accepted());
            assertTrue(fixture.call(TOWNY, "CANCEL", new Protocol.Cancel(audit.reason())).accepted());
            Protocol.WorkerCommand retry = fixture.commands().getFirst();
            assertNotEquals(first.commandId(), retry.commandId());
            assertEquals(audit, retry.body(Protocol.CancellationCommand.class).cancellation());
            fixture.engine.cancel(audit.cancellationId());
            assertTrue(fixture.ack(retry, 1, true).accepted());
            assertTrue(fixture.call(TOWNY, "CANCEL", new Protocol.Cancel(audit.reason())).accepted());
            assertTrue(fixture.commands().isEmpty(), "Successful cancellation ACK awaits its existing runtime report without creating a second command");
            assertTrue(fixture.call(WORKER, "REPORT", new Protocol.WorkerReport(1,
                    Protocol.RuntimeStatus.RETURN_ONLY, null, fixture.engine.snapshot())).accepted());
            assertEquals(audit, fixture.view().cancellation());
            assertEquals(audit.outcomeId(), fixture.view().settlement().outcomeId());
        }
    }

    @Test void settlesBeforeDeletionAndRetainsAnIdempotentTombstoneAcrossRestart() throws Exception {
        UUID siege;
        Protocol.WorkerCommand cleanup;
        Protocol.WorkerReport terminal;
        try (Fixture fixture = new Fixture()) {
            siege = fixture.siege;
            terminal = fixture.terminal();
            assertEquals(Protocol.CleanupStatus.DRAINING, fixture.view().cleanupStatus());
            assertEquals("SETTLEMENT_PENDING", fixture.cleanup().code());
            fixture.settle();
            assertFalse(fixture.call(TOWNY, "CLEANUP_REQUEST", new Protocol.CleanupRequest(1)).accepted());
            assertFalse(fixture.call(WORKER, "CLEANUP_REQUEST", new Protocol.CleanupRequest(2)).accepted());
            assertTrue(fixture.cleanup().accepted());
            cleanup = fixture.commands().getFirst();
            assertEquals("CLEANUP", cleanup.type());
            assertEquals(new Protocol.CleanupTicket(fixture.view().settlement().outcomeId(), 1), cleanup.body(Protocol.CleanupTicket.class));
            assertTrue(fixture.cleanup().accepted());
            assertEquals(List.of(cleanup), fixture.commands(), "Retries cannot create two destruction commands");
            assertEquals("CLOSED", fixture.call(WORKER, "REPORT", terminal).code());
            assertFalse(fixture.ack(cleanup, 2, true).accepted());
            assertTrue(fixture.ack(cleanup, 1, false).accepted());
            assertEquals(Protocol.CleanupStatus.DELETION_PENDING, fixture.view().cleanupStatus());
            assertTrue(fixture.cleanup().accepted());
            Protocol.WorkerCommand retry = fixture.commands().getFirst();
            assertNotEquals(cleanup.commandId(), retry.commandId());
            assertFalse(fixture.ack(cleanup, 1, true).accepted(), "An old failed attempt cannot acknowledge a new deletion");
            cleanup = retry;
        }
        try (Fixture restarted = new Fixture(siege)) {
            assertEquals(List.of(cleanup), restarted.commands(), "A crash retains the exact deletion permit");
            assertTrue(restarted.ack(cleanup, 1, true).accepted());
            assertTrue(restarted.ack(cleanup, 1, true).accepted());
            assertEquals(Protocol.Lifecycle.CLOSED, restarted.view().lifecycle());
            assertEquals(Protocol.CleanupStatus.DELETED, restarted.view().cleanupStatus());
            assertTrue(restarted.commands().isEmpty());
            assertEquals("CLOSED", restarted.call(WORKER, "REPORT", terminal).code());
            assertFalse(restarted.call(TOWNY, "REGION", new Protocol.RegionChoice("eu")).accepted());
            assertFalse(restarted.call(TOWNY, "RETRY", null).accepted());
            assertFalse(restarted.call(TOWNY, "DECLARE", restarted.view().definition()).accepted());
            assertFalse(restarted.state.mayDownload(WORKER, restarted.view().definition().snapshot().sha256()));
            assertTrue(restarted.cleanup().accepted(), "Post-deletion retry is a read-only success");
        }
        try (Fixture restarted = new Fixture(siege)) {
            assertEquals(Protocol.Lifecycle.CLOSED, restarted.view().lifecycle());
            assertEquals(Protocol.CleanupStatus.DELETED, restarted.view().cleanupStatus());
        }
    }

    @Test void waitsForInboundEntryOfflineOwnershipAndTheLastReturnAcknowledgment() throws Exception {
        UUID siege;
        UUID player = UUID.randomUUID();
        UUID entry = UUID.randomUUID();
        try (Fixture fixture = new Fixture()) {
            siege = fixture.siege;
            UUID grant = fixture.grant(player);
            assertTrue(fixture.call(TOWNY, "CUSTODY_BEGIN", new Custody.Begin(entry, player, siege,
                    Custody.Reason.ENTRY, 0, 1, grant, true, null)).accepted());
            fixture.terminal(); fixture.settle();
            assertEquals("CUSTODY_PENDING", fixture.cleanup().code(), "Even an entry with main ownership blocks destruction");
            assertFalse(fixture.call(TOWNY, "CUSTODY_BEGIN", new Custody.Begin(UUID.randomUUID(), UUID.randomUUID(), siege,
                    Custody.Reason.ENTRY, 0, 1, grant, true, null)).accepted(), "Terminal siege refuses fresh entry");
            fixture.finish(TOWNY, WORKER, entry, player, 0, true);
            assertEquals("CUSTODY_PENDING", fixture.cleanup().code());
        }
        try (Fixture restarted = new Fixture(siege)) {
            assertEquals("CUSTODY_PENDING", restarted.cleanup().code(), "Disconnected persisted worker ownership is sufficient to hold cleanup");
            UUID returning = UUID.randomUUID();
            assertTrue(restarted.call(WORKER, "CUSTODY_BEGIN", new Custody.Begin(returning, player, siege,
                    Custody.Reason.RETURN, 1, 1, null, false, null)).accepted());
            restarted.finish(WORKER, TOWNY, returning, player, 1, false);
            assertEquals(Custody.Kind.TOWNY, Protocol.read(restarted.call(TOWNY, "CUSTODY_GET", new Custody.Player(player)), Custody.View.class).owner().kind());
            assertEquals("CUSTODY_PENDING", restarted.cleanup().code(), "Main ownership alone does not finish an unacknowledged return");
            restarted.advance(TOWNY, returning, player, 2, Custody.Phase.COMPLETE, "complete", null);
            assertTrue(restarted.cleanup().accepted());
        }
    }

    @Test void uncertainCustodyAndLateGameplayAcknowledgmentsCannotUnlockCleanup() throws Exception {
        try (Fixture fixture = new Fixture()) {
            UUID player = UUID.randomUUID(); UUID transfer = UUID.randomUUID(); UUID grant = fixture.grant(player);
            assertTrue(fixture.call(TOWNY, "CUSTODY_BEGIN", new Custody.Begin(transfer, player, fixture.siege,
                    Custody.Reason.ENTRY, 0, 1, grant, true, null)).accepted());
            Protocol.WorkerCommand unacknowledgedGrant = fixture.commands().getFirst();
            fixture.terminal(); fixture.settle();
            assertTrue(fixture.call(TOWNY, "CUSTODY_RECONCILE", new Custody.Evidence(player, transfer, "Uncertain source save")).accepted());
            assertEquals("CUSTODY_PENDING", fixture.cleanup().code());
            assertEquals("CLOSED", fixture.ack(unacknowledgedGrant, 1, false).code());
            assertEquals(Protocol.Lifecycle.OUTCOME_RECORDED, fixture.view().lifecycle());
            assertEquals(Protocol.CleanupStatus.DRAINING, fixture.view().cleanupStatus());
            assertTrue(fixture.commands().isEmpty(), "Terminal instances no longer receive stale gameplay commands");
        }
    }

    @Test void closureEscrowSurvivesDeletionAndRestartBeforeOfflinePlayerReturns() throws Exception {
        UUID siege; UUID player = UUID.randomUUID(); UUID closure = UUID.randomUUID();
        try (Fixture fixture = new Fixture()) {
            siege = fixture.siege; fixture.enter(player);
            assertFalse(fixture.beginClosure(closure, player).accepted(), "Escrow cannot close a live battle");
            fixture.terminal(); fixture.settle();
            fixture.capability(TOWNY, false, List.of("paper-core"));
            assertTrue(fixture.beginClosure(closure, player).accepted(), "Main may be offline while custody moves into coordinator escrow");
            fixture.advance(WORKER, closure, player, 1, Custody.Phase.SOURCE_FROZEN, "offline-image", fixture.payload());
            assertEquals("CUSTODY_PENDING", fixture.cleanup().code(), "An image without confirmed source drain never permits deletion");
            fixture.advance(WORKER, closure, player, 1, Custody.Phase.ESCROWED, "offline-drain", null);
            Custody.View escrow = fixture.custody(player);
            assertEquals(Custody.Backend.escrow(escrow.transfer().source()), escrow.owner());
            assertEquals(2, escrow.ownershipEpoch()); assertEquals(3, escrow.transfer().destinationEpoch());
            fixture.advance(WORKER, closure, player, 1, Custody.Phase.ESCROWED, "offline-drain", null);
            assertFalse(fixture.call(WORKER, "CUSTODY_ADVANCE", new Custody.Advance(closure, player, 1,
                    Custody.Phase.ESCROWED, "different-drain", null)).accepted());
            assertFalse(fixture.route(player).allowed());
            assertTrue(fixture.cleanup().accepted());
            assertTrue(fixture.ack(fixture.commands().getFirst(), 1, true).accepted());
            assertEquals(Protocol.Lifecycle.CLOSED, fixture.view().lifecycle());
        }
        try (Fixture restarted = new Fixture(siege)) {
            restarted.capability(WORKER, false, List.of("paper-core"));
            assertEquals(Custody.Kind.ESCROW, restarted.custody(player).owner().kind());
            Custody.Route route = restarted.route(player);
            assertTrue(route.allowed()); assertEquals("towny", route.serverName()); assertEquals(3, route.ownershipEpoch());
            assertFalse(restarted.beginClosure(UUID.randomUUID(), player).accepted(), "Escrow is an owner the worker cannot impersonate");
            restarted.deliverClosure(closure, player);
            assertEquals(Custody.Backend.towny(), restarted.custody(player).owner());
            assertEquals(3, restarted.custody(player).ownershipEpoch());
            restarted.advance(TOWNY, closure, player, 3, Custody.Phase.COMPLETE, "delivered", null);
            assertFalse(restarted.call(WORKER, "CUSTODY_ADVANCE", new Custody.Advance(closure, player, 1,
                    Custody.Phase.SOURCE_FROZEN, "replacement-image", restarted.payload())).accepted());
            assertEquals(Protocol.CleanupStatus.DELETED, restarted.view().cleanupStatus());
        }
    }

    @Test void missingEscrowImageBlocksRoutesDeliveryAndAnAlreadyIssuedCleanupAcknowledgment() throws Exception {
        try (Fixture fixture = new Fixture()) {
            UUID player = UUID.randomUUID(); UUID closure = UUID.randomUUID();
            fixture.enter(player); fixture.terminal(); fixture.settle();
            assertTrue(fixture.beginClosure(closure, player).accepted());
            fixture.advance(WORKER, closure, player, 1, Custody.Phase.SOURCE_FROZEN, "offline-image", fixture.payload());
            fixture.advance(WORKER, closure, player, 1, Custody.Phase.ESCROWED, "offline-drain", null);
            assertTrue(fixture.cleanup().accepted());
            Protocol.WorkerCommand cleanup = fixture.commands().getFirst();
            Path image = directory.resolve("data/custody-payloads/" + closure + ".json");
            byte[] saved = Files.readAllBytes(image); Files.delete(image);
            assertFalse(fixture.route(player).allowed());
            assertThrows(java.io.IOException.class, () -> fixture.custody(player));
            assertThrows(java.io.IOException.class, () -> fixture.ack(cleanup, 1, true));
            assertThrows(java.io.IOException.class, () -> fixture.advance(TOWNY, closure, player, 2,
                    Custody.Phase.DESTINATION_STAGED, "main-staged", null));
            assertEquals(Protocol.CleanupStatus.DELETION_PENDING, fixture.view().cleanupStatus());
            Files.write(image, saved);
            fixture.capability(TOWNY, true, List.of("paper-core", "different:adapter"));
            assertFalse(fixture.route(player).allowed());
            assertEquals("INCOMPATIBLE", fixture.call(TOWNY, "CUSTODY_ADVANCE", new Custody.Advance(closure, player, 2,
                    Custody.Phase.DESTINATION_STAGED, "main-staged", null)).code());
            fixture.capability(TOWNY, true, List.of("paper-core"));
            assertTrue(fixture.route(player).allowed());
            assertTrue(fixture.ack(cleanup, 1, true).accepted());
        }
    }

    @Test void uncertainClosureEscrowRemainsHeldAndNeverReturnsToWorkerRouting() throws Exception {
        try (Fixture fixture = new Fixture()) {
            UUID player = UUID.randomUUID(); UUID closure = UUID.randomUUID();
            fixture.enter(player); fixture.terminal(); fixture.settle();
            assertTrue(fixture.beginClosure(closure, player).accepted());
            fixture.advance(WORKER, closure, player, 1, Custody.Phase.SOURCE_FROZEN, "offline-image", fixture.payload());
            fixture.advance(WORKER, closure, player, 1, Custody.Phase.ESCROWED, "offline-drain", null);
            assertTrue(fixture.call(TOWNY, "CUSTODY_RECONCILE", new Custody.Evidence(player, closure, "Main staging is uncertain")).accepted());
            assertEquals("CUSTODY_PENDING", fixture.cleanup().code());
            assertFalse(fixture.route(player).allowed()); assertEquals("towny", fixture.route(player).serverName());
        }
    }

    private final class Fixture implements AutoCloseable {
        final CoordinatorState state;
        final UUID siege;
        SiegeEngine engine;

        Fixture() throws Exception { this(null, true); }
        Fixture(UUID existing) throws Exception { this(existing, true); }
        Fixture(boolean assigned) throws Exception { this(null, assigned); }
        Fixture(UUID existing, boolean assigned) throws Exception {
            var token = new CoordinatorConfig.TokenReference("UNUSED_TEST_TOKEN", null);
            var config = new CoordinatorConfig("127.0.0.1", 0, directory.resolve("data"), 1_000_000,
                    token, List.of(new CoordinatorConfig.Worker("eu-1", "eu", token)));
            var artifacts = new ArtifactStore(directory.resolve("artifacts"), 1_000_000);
            state = new CoordinatorState(config, artifacts);
            siege = existing == null ? UUID.randomUUID() : existing;
            var capability = new Custody.Capability("paper-items-v1", "1.21.8", 4440, List.of("paper-core"),
                    true, System.currentTimeMillis() + 90_000);
            assertTrue(call(TOWNY, "CUSTODY_CAPABILITY", capability).accepted());
            assertTrue(call(WORKER, "CUSTODY_CAPABILITY", capability).accepted());
            if (existing != null) return;
            byte[] bytes = "immutable-town-snapshot".getBytes(StandardCharsets.UTF_8);
            Path original = Files.write(directory.resolve("snapshot.nbt"), bytes);
            String hash = ArtifactStore.hash(original); artifacts.put(hash, new ByteArrayInputStream(bytes));
            var rules = new SiegeEngine.Rules(100, 100, 1, 1, 1, 1, false, 1, SiegeEngine.Aggregation.NET, 1);
            var snapshot = new Protocol.Snapshot(UUID.randomUUID(), hash, bytes.length,
                    new Protocol.Bounds(UUID.randomUUID(), 0, 0, 0, 100, 100, 100), List.of(), 1);
            var definition = new Protocol.Definition(siege, UUID.randomUUID(), UUID.randomUUID(), null, "Town", "Attackers",
                    "test:normal", snapshot, 20, 20, 20, 5, -4, 90, rules, 0, 0, true, "test:outcome", Map.of());
            assertTrue(call(TOWNY, "DECLARE", definition).accepted());
            if (assigned) {
                assertTrue(call(TOWNY, "REGION", new Protocol.RegionChoice("eu")).accepted());
                assertTrue(ack(commands().getFirst(), 1, true).accepted());
            }
            engine = new SiegeEngine(new SiegeEngine.Spec(siege, snapshot.snapshotId(), rules));
        }
        Protocol.Response call(ControlAuth.Principal principal, String type, Object value) throws Exception {
            return state.handle(principal, Protocol.request(UUID.randomUUID(), type, siege, -1, ACTOR, value));
        }
        Protocol.SiegeView view() throws Exception { return Protocol.read(call(TOWNY, "GET", null), Protocol.SiegeView.class); }
        List<Protocol.WorkerCommand> commands() throws Exception {
            return Protocol.read(call(WORKER, "POLL", null), Protocol.WorkerCommands.class).commands();
        }
        UUID grant(UUID player) throws Exception {
            UUID id = UUID.randomUUID(); long now = System.currentTimeMillis();
            assertTrue(call(TOWNY, "GRANT", new Protocol.GrantUpdate(new SiegeEngine.Grant(id, player,
                    SiegeEngine.Side.ATTACKERS, Set.of(SiegeEngine.Scope.ENTER), null, now - 1000, now + 300_000))).accepted());
            return id;
        }
        Protocol.WorkerReport terminal() throws Exception {
            var plan = new SiegeEngine.BattlePlan(UUID.randomUUID(), 1_000, 2_000);
            assertTrue(call(TOWNY, "AUTHORIZE", new Protocol.BattleAuthorization(plan, List.of())).accepted());
            engine.authorize(plan, List.of()); engine.tick(1_000, List.of()); engine.tick(2_000, List.of());
            var report = new Protocol.WorkerReport(1, Protocol.RuntimeStatus.RETURN_ONLY, null, engine.snapshot());
            Protocol.Response accepted = call(WORKER, "REPORT", report);
            assertTrue(accepted.accepted(), accepted.message()); return report;
        }
        void settle() throws Exception {
            assertTrue(call(TOWNY, "SETTLEMENT", new Protocol.SettlementReceipt(view().settlement().outcomeId(),
                    Protocol.SettlementStatus.APPLIED, List.of(), null)).accepted());
        }
        Protocol.Response cleanup() throws Exception { return call(WORKER, "CLEANUP_REQUEST", new Protocol.CleanupRequest(1)); }
        Protocol.Response ack(Protocol.WorkerCommand command, long epoch, boolean succeeded) throws Exception {
            return call(WORKER, "ACK", new Protocol.WorkerAck(command.commandId(), epoch, succeeded, succeeded ? null : "disk busy"));
        }
        Custody.View custody(UUID player) throws Exception {
            return Protocol.read(call(TOWNY, "CUSTODY_GET", new Custody.Player(player)), Custody.View.class);
        }
        Custody.Route route(UUID player) throws Exception {
            return Protocol.read(call(new ControlAuth.Principal(ControlAuth.Role.PROXY, null, null), "CUSTODY_ROUTE",
                    new Custody.Player(player)), Custody.Route.class);
        }
        void capability(ControlAuth.Principal principal, boolean ready, List<String> adapters) throws Exception {
            assertTrue(call(principal, "CUSTODY_CAPABILITY", new Custody.Capability("paper-items-v1", "1.21.8", 4440,
                    adapters, ready, System.currentTimeMillis() + 90_000)).accepted());
        }
        void enter(UUID player) throws Exception {
            UUID entry = UUID.randomUUID(); UUID grant = grant(player);
            assertTrue(call(TOWNY, "CUSTODY_BEGIN", new Custody.Begin(entry, player, siege,
                    Custody.Reason.ENTRY, 0, 1, grant, true, null)).accepted());
            finish(TOWNY, WORKER, entry, player, 0, true);
        }
        Protocol.Response beginClosure(UUID closure, UUID player) throws Exception {
            return call(WORKER, "CUSTODY_BEGIN", new Custody.Begin(closure, player, siege,
                    Custody.Reason.CLOSURE_RETURN, 1, 1, null, false, null));
        }
        Custody.Payload payload() {
            return new Custody.Payload("paper-items-v1", "1.21.8", 4440,
                    Base64.getEncoder().encodeToString("current-gear-and-loot".getBytes(StandardCharsets.UTF_8)), Map.of());
        }
        void deliverClosure(UUID transfer, UUID player) throws Exception {
            advance(TOWNY, transfer, player, 2, Custody.Phase.DESTINATION_STAGED, "main-staged", null);
            advance(TOWNY, transfer, player, 2, Custody.Phase.OWNERSHIP_COMMITTED, "main-staged", null);
            advance(TOWNY, transfer, player, 3, Custody.Phase.ACTIVATED, "main-active", null);
            advance(TOWNY, transfer, player, 3, Custody.Phase.COMPLETE, "delivered", null);
        }
        void advance(ControlAuth.Principal principal, UUID transfer, UUID player, long epoch,
                     Custody.Phase phase, String receipt, Custody.Payload payload) throws Exception {
            var result = call(principal, "CUSTODY_ADVANCE", new Custody.Advance(transfer, player, epoch, phase, receipt, payload));
            assertTrue(result.accepted(), phase + ": " + result.message());
        }
        void finish(ControlAuth.Principal source, ControlAuth.Principal destination, UUID transfer, UUID player,
                    long epoch, boolean complete) throws Exception {
            var payload = new Custody.Payload("paper-items-v1", "1.21.8", 4440,
                    Base64.getEncoder().encodeToString("current-gear-and-loot".getBytes(StandardCharsets.UTF_8)), Map.of());
            advance(source, transfer, player, epoch, Custody.Phase.SOURCE_FROZEN, "saved", payload);
            advance(source, transfer, player, epoch, Custody.Phase.ESCROWED, "drained", null);
            advance(destination, transfer, player, epoch, Custody.Phase.DESTINATION_STAGED, "staged", null);
            advance(destination, transfer, player, epoch, Custody.Phase.OWNERSHIP_COMMITTED, "staged", null);
            advance(destination, transfer, player, epoch + 1, Custody.Phase.ACTIVATED, "activated", null);
            if (complete) advance(destination, transfer, player, epoch + 1, Custody.Phase.COMPLETE, "complete", null);
        }
        @Override public void close() throws Exception { state.close(); }
    }
}
