package com.earthpol.siege.coordinator;

import com.earthpol.siege.control.Protocol;
import com.earthpol.siege.custody.Custody;
import com.earthpol.siege.runtime.core.SiegeEngine;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

class CustodyRecoveryTest {
    private static final ControlAuth.Principal MAIN=new ControlAuth.Principal(ControlAuth.Role.TOWNY,null,null);
    private static final ControlAuth.Principal WORKER=new ControlAuth.Principal(ControlAuth.Role.WORKER,"eu-1","eu");
    private static final Protocol.Actor ADMIN=new Protocol.Actor("administrator:test",true);
    @TempDir Path directory;
    private final UUID player=UUID.randomUUID(),siege=UUID.randomUUID(),grant=UUID.randomUUID();
    private final Custody.Backend worker=new Custody.Backend(Custody.Kind.WORKER,"eu-1",siege,1);
    private final Custody.Payload loot=image("current surviving gear and loot");
    private Protocol.Lifecycle lifecycle=Protocol.Lifecycle.READY;
    private CustodyState state;

    private static Custody.Payload image(String value) {return new Custody.Payload("codec","1.21.8",4440,
            Base64.getEncoder().encodeToString(value.getBytes(java.nio.charset.StandardCharsets.UTF_8)),Map.of());}
    private CoordinatorConfig config() {return new CoordinatorConfig("127.0.0.1",0,directory,1_000,
            new CoordinatorConfig.TokenReference("TEST_MAIN",null),List.of(new CoordinatorConfig.Worker("eu-1","eu",new CoordinatorConfig.TokenReference("TEST_WORKER",null),"siege-eu")));}
    private CustodyState.SiegeAccess lookup(UUID id) {
        var snapshot=new Protocol.Snapshot(UUID.randomUUID(),"a".repeat(64),1,new Protocol.Bounds(UUID.randomUUID(),0,0,0,10,10,10),List.of(),1);
        var rules=new SiegeEngine.Rules(1000,1000,1,1,1,1,false,1,SiegeEngine.Aggregation.NET,1);
        var definition=new Protocol.Definition(siege,UUID.randomUUID(),UUID.randomUUID(),null,"Town","Attackers","test:conquest",snapshot,2,2,2,1,-1,10,rules,0,0,true,"test:politics",Map.of());
        var view=new Protocol.SiegeView(definition,"eu","eu-1",1,lifecycle,1,null,List.of(),null,null);
        long now=System.currentTimeMillis();return new CustodyState.SiegeAccess(view,List.of(new SiegeEngine.Grant(grant,player,SiegeEngine.Side.ATTACKERS,
                Set.of(SiegeEngine.Scope.ENTER),null,now-1000,now+300_000)));
    }
    private Protocol.Response call(ControlAuth.Principal principal,String type,Object body)throws Exception {
        return state.handle(principal,Protocol.request(UUID.randomUUID(),type,null,-1,ADMIN,body),this::lookup);
    }
    private void capability(ControlAuth.Principal principal,boolean ready)throws Exception {
        assertTrue(call(principal,"CUSTODY_CAPABILITY",new Custody.Capability("codec","1.21.8",4440,List.of("standard"),ready,System.currentTimeMillis()+90_000)).accepted());
    }
    private void advance(ControlAuth.Principal principal,UUID transfer,long epoch,Custody.Phase phase,String receipt,Custody.Payload payload)throws Exception {
        var response=call(principal,"CUSTODY_ADVANCE",new Custody.Advance(transfer,player,epoch,phase,receipt,payload));assertTrue(response.accepted(),response.message());
    }
    private UUID escrow()throws Exception {
        capability(MAIN,true);capability(WORKER,true);UUID entry=UUID.randomUUID();
        assertTrue(call(MAIN,"CUSTODY_BEGIN",new Custody.Begin(entry,player,siege,Custody.Reason.ENTRY,0,1,grant,true,null)).accepted());
        advance(MAIN,entry,0,Custody.Phase.SOURCE_FROZEN,"entry-source",image("entry gear"));advance(MAIN,entry,0,Custody.Phase.ESCROWED,"entry-drain",null);
        advance(WORKER,entry,0,Custody.Phase.DESTINATION_STAGED,"entry-stage",null);advance(WORKER,entry,0,Custody.Phase.OWNERSHIP_COMMITTED,"entry-stage",null);
        advance(WORKER,entry,1,Custody.Phase.ACTIVATED,"entry-active",null);advance(WORKER,entry,1,Custody.Phase.COMPLETE,"entry-complete",null);
        lifecycle=Protocol.Lifecycle.OUTCOME_RECORDED;UUID closure=UUID.randomUUID();
        assertTrue(call(WORKER,"CUSTODY_BEGIN",new Custody.Begin(closure,player,siege,Custody.Reason.CLOSURE_RETURN,1,1,null,true,null)).accepted());
        advance(WORKER,closure,1,Custody.Phase.SOURCE_FROZEN,"closure-source",loot);advance(WORKER,closure,1,Custody.Phase.ESCROWED,"closure-drain",null);return closure;
    }
    private Custody.RecoveryInspection inspect()throws Exception {return Protocol.read(call(MAIN,"CUSTODY_INSPECT",new Custody.Player(player)),Custody.RecoveryInspection.class);}
    private Custody.RecoveryProof proof(Custody.RecoveryPlan plan,String stage,String observed) {
        return new Custody.RecoveryProof(plan.planId(),player,plan.transferId(),plan.ownershipEpoch(),Custody.Backend.towny(),true,stage,
                "exact-main-journal","observed-global-receipt","b".repeat(64),observed,Protocol.fingerprint(loot),"Observed exact saved main image",System.currentTimeMillis());
    }

    @Test void resumedClosureEscrowNeedsOnlyMainEvidenceAndSurvivesCoordinatorRestart()throws Exception {
        UUID closure;Custody.RecoveryPlan plan;
        try(var opened=new CustodyState(config())) {
            state=opened;closure=escrow();capability(WORKER,false);
            var prepared=call(MAIN,"CUSTODY_RECOVERY_PREPARE",new Custody.RecoveryRequest(player,closure,2));assertTrue(prepared.accepted(),prepared.message());
            var inspection=Protocol.read(prepared,Custody.RecoveryInspection.class);plan=inspection.plan();
            assertEquals(Custody.Phase.ESCROWED,inspection.heldPhase());assertEquals(List.of(Custody.Backend.towny()),plan.requiredBackends());
            assertEquals(ADMIN.id(),plan.requestedBy().actorId());assertFalse(Protocol.JSON.toJson(inspection).contains("itemsBase64"));
            assertEquals("UNPROVEN",call(MAIN,"CUSTODY_RECOVERY_COMMIT",new Custody.RecoveryCommit(player,closure,2,plan.planId())).code());
            assertEquals("FORBIDDEN",call(WORKER,"CUSTODY_RECOVERY_PROVE",proof(plan,"UNSTAGED","b".repeat(64))).code());
            assertTrue(call(MAIN,"CUSTODY_RECOVERY_PROVE",proof(plan,"UNSTAGED","b".repeat(64))).accepted());
            assertEquals(Custody.RecoveryStatus.READY,inspect().plan().status());
        }
        try(var opened=new CustodyState(config())) {
            state=opened;assertEquals(plan.planId(),inspect().plan().planId());
            assertEquals("OWNERSHIP_CONFLICT",call(MAIN,"CUSTODY_RECOVERY_COMMIT",new Custody.RecoveryCommit(player,closure,3,plan.planId())).code());
            assertEquals("STALE",call(MAIN,"CUSTODY_RECOVERY_COMMIT",new Custody.RecoveryCommit(player,closure,2,UUID.randomUUID())).code());
            var committed=call(MAIN,"CUSTODY_RECOVERY_COMMIT",new Custody.RecoveryCommit(player,closure,2,plan.planId()));assertTrue(committed.accepted(),committed.message());
            var inspection=Protocol.read(committed,Custody.RecoveryInspection.class);assertEquals(Custody.Phase.ESCROWED,inspection.view().transfer().phase());
            assertEquals(Custody.Backend.escrow(worker),inspection.view().owner());assertEquals(2,inspection.view().ownershipEpoch());
            assertEquals(ADMIN.id(),inspection.plan().committedBy().actorId());
            assertTrue(call(MAIN,"CUSTODY_RECOVERY_COMMIT",new Custody.RecoveryCommit(player,closure,2,plan.planId())).accepted());
            advance(MAIN,closure,2,Custody.Phase.DESTINATION_STAGED,"main-staged",null);advance(MAIN,closure,2,Custody.Phase.OWNERSHIP_COMMITTED,"main-staged",null);
            advance(MAIN,closure,3,Custody.Phase.ACTIVATED,"main-active",null);advance(MAIN,closure,3,Custody.Phase.COMPLETE,"main-complete",null);
            assertEquals(Custody.Backend.towny(),inspect().view().owner());assertTrue(state.cleanupBlockers(siege).isEmpty());
        }
    }
    @Test void mismatchedImagesUnsupportedStagesAndQuarantineCannotAuthorizeResume()throws Exception {
        try(var opened=new CustodyState(config())) {
            state=opened;UUID closure=escrow();assertTrue(call(MAIN,"CUSTODY_RECOVERY_PREPARE",new Custody.RecoveryRequest(player,closure,2)).accepted());var plan=inspect().plan();
            assertEquals("UNPROVEN",call(MAIN,"CUSTODY_RECOVERY_PROVE",proof(plan,"UNSTAGED","c".repeat(64))).code());
            assertEquals("UNPROVEN",call(MAIN,"CUSTODY_RECOVERY_PROVE",proof(plan,"IMPORT_INTENT","b".repeat(64))).code());
            capability(MAIN,false);assertEquals("UNAVAILABLE",call(MAIN,"CUSTODY_RECOVERY_PROVE",proof(plan,"UNSTAGED","b".repeat(64))).code());
            assertEquals(Custody.RecoveryStatus.WAITING,inspect().plan().status());
            var ordinary=Protocol.request(UUID.randomUUID(),"CUSTODY_RECOVERY_PREPARE",null,-1,Protocol.Actor.system("ordinary"),new Custody.RecoveryRequest(player,closure,2));
            assertEquals("FORBIDDEN",state.handle(MAIN,ordinary,this::lookup).code());
        }
    }
    @Test void missingImmutablePayloadPreventsInspectionAndCommit()throws Exception {
        try(var opened=new CustodyState(config())) {
            state=opened;UUID closure=escrow();assertTrue(call(MAIN,"CUSTODY_RECOVERY_PREPARE",new Custody.RecoveryRequest(player,closure,2)).accepted());var plan=inspect().plan();
            assertTrue(call(MAIN,"CUSTODY_RECOVERY_PROVE",proof(plan,"UNSTAGED","b".repeat(64))).accepted());
            Files.delete(directory.resolve("custody-payloads").resolve(closure+".json"));
            assertThrows(java.io.IOException.class,this::inspect);
            assertThrows(java.io.IOException.class,()->call(MAIN,"CUSTODY_RECOVERY_COMMIT",new Custody.RecoveryCommit(player,closure,2,plan.planId())));
        }
    }
    @Test void discardNeedsClosedAssignmentAndFreshOfflineProofAndRemovesOnlyItsPayload() throws Exception {
        UUID closure;
        byte[] original;
        Path payloadFile;
        Path retainedFile;
        Custody.RecoveryCommit commit;
        try (var opened = new CustodyState(config())) {
            state = opened;
            closure = escrow();
            payloadFile = directory.resolve("custody-payloads").resolve(closure + ".json");
            try (var payloads = Files.list(payloadFile.getParent())) {
                retainedFile = payloads.filter(path -> path.getFileName().toString().endsWith(".json") && !path.equals(payloadFile))
                        .findFirst().orElseThrow();
            }
            original = Files.readAllBytes(payloadFile);
            var request = new Custody.DiscardRequest(player, closure, 2, Protocol.fingerprint(loot), "Authorized escrow discard");
            assertEquals("CONFLICT", call(MAIN, "CUSTODY_DISCARD_PREPARE", request).code(), "Source siege must be closed");
            lifecycle = Protocol.Lifecycle.CLOSED;
            var wrong = new Custody.DiscardRequest(player, closure, 2, "c".repeat(64), request.reason());
            assertEquals("CONFLICT", call(MAIN, "CUSTODY_DISCARD_PREPARE", wrong).code());
            assertEquals("FORBIDDEN", call(WORKER, "CUSTODY_DISCARD_PREPARE", request).code());
            var prepared = call(MAIN, "CUSTODY_DISCARD_PREPARE", request);
            assertTrue(prepared.accepted(), prepared.message());
            var plan = inspect().plan();
            assertEquals(request.reason(), plan.discardReason());
            assertEquals(ADMIN.id(), plan.requestedBy().actorId());
            assertEquals(Custody.Backend.escrow(worker), inspect().view().owner());
            assertFalse(Protocol.read(call(MAIN, "CUSTODY_ROUTE", new Custody.Player(player)), Custody.Route.class).allowed());
            commit = new Custody.RecoveryCommit(player, closure, 2, plan.planId());
            assertEquals("UNPROVEN", call(MAIN, "CUSTODY_DISCARD_COMMIT", commit).code());
            assertEquals("STALE", call(MAIN, "CUSTODY_RECOVERY_COMMIT", commit).code());
            var attempt = new Custody.Advance(closure, player, 2, Custody.Phase.DESTINATION_STAGED, "old", null);
            assertEquals("RECONCILIATION_REQUIRED", call(MAIN, "CUSTODY_ADVANCE", attempt).code());
            assertEquals("UNPROVEN", call(MAIN, "CUSTODY_RECOVERY_PROVE", proof(plan, "UNSTAGED", "b".repeat(64))).code());
            assertEquals("UNPROVEN", call(MAIN, "CUSTODY_RECOVERY_PROVE", proof(plan, "DISCARD_READY", "c".repeat(64))).code());
            assertTrue(call(MAIN, "CUSTODY_RECOVERY_PROVE", proof(plan, "DISCARD_READY", "b".repeat(64))).accepted());
            assertEquals(Custody.RecoveryStatus.READY, inspect().plan().status());
            capability(MAIN, false);
            assertEquals("UNAVAILABLE", call(MAIN, "CUSTODY_DISCARD_COMMIT", commit).code());
            assertTrue(Files.exists(payloadFile), "No payload deletion before durable commit");
            capability(MAIN, true);
            var committed = call(MAIN, "CUSTODY_DISCARD_COMMIT", commit);
            assertTrue(committed.accepted(), committed.message());
            var result = inspect();
            assertEquals(Custody.Backend.towny(), result.view().owner());
            assertEquals(3, result.view().ownershipEpoch());
            assertEquals(Custody.Phase.COMPLETE, result.view().transfer().phase());
            assertEquals(Protocol.fingerprint(loot), result.view().transfer().discard().payloadFingerprint());
            assertEquals(ADMIN.id(), result.view().transfer().discard().committedBy().actorId());
            assertTrue(result.view().transfer().receipts().containsKey(Custody.Phase.ESCROWED));
            assertFalse(result.view().transfer().receipts().containsKey(Custody.Phase.DESTINATION_STAGED));
            var view = call(MAIN, "CUSTODY_GET", new Custody.Player(player));
            assertNull(Protocol.read(view, Custody.View.class).transfer().payload());
            assertFalse(Protocol.JSON.toJson(view).contains("itemsBase64"));
            assertFalse(Files.exists(payloadFile));
            assertTrue(Files.exists(retainedFile));
            assertTrue(Protocol.read(call(MAIN, "CUSTODY_ROUTE", new Custody.Player(player)), Custody.Route.class).allowed());
            assertEquals("DISCARDED", call(MAIN, "CUSTODY_ADVANCE", attempt).code());
            assertTrue(call(MAIN, "CUSTODY_DISCARD_COMMIT", commit).accepted(), "Idempotent on exact plan and original epoch");
        }

        // Recreate only the original exact escrow file to model interruption after ledger publication and before unlink.
        Files.write(payloadFile, original);
        try (var reopened = new CustodyState(config())) {
            state = reopened;
            assertFalse(Files.exists(payloadFile));
            assertTrue(Files.exists(retainedFile));
            assertEquals(3, inspect().view().ownershipEpoch());
            assertEquals(closure, inspect().view().transfer().transferId());
            assertTrue(call(MAIN, "CUSTODY_DISCARD_COMMIT", commit).accepted());
        }
    }

    @Test void discardAbortResumesOriginalUntouchedEscrowAndRejectsOldProofs() throws Exception {
        try (var opened = new CustodyState(config())) {
            state = opened;
            UUID closure = escrow();
            lifecycle = Protocol.Lifecycle.CLOSED;
            var exact = new Custody.DiscardRequest(player, closure, 2, Protocol.fingerprint(loot), "Authorized discard");
            assertTrue(call(MAIN, "CUSTODY_DISCARD_PREPARE", exact).accepted());
            var plan = inspect().plan();
            var observation = proof(plan, "DISCARD_READY", "b".repeat(64));
            assertTrue(call(MAIN, "CUSTODY_RECOVERY_PROVE", observation).accepted());
            var command = new Custody.RecoveryCommit(player, closure, 2, plan.planId());
            assertTrue(call(MAIN, "CUSTODY_DISCARD_ABORT", command).accepted());
            assertTrue(call(MAIN, "CUSTODY_DISCARD_ABORT", command).accepted());
            assertEquals(Custody.Phase.ESCROWED, inspect().view().transfer().phase());
            assertEquals(Custody.Backend.escrow(worker), inspect().view().owner());
            assertEquals(2, inspect().view().ownershipEpoch());
            assertEquals(loot, Protocol.read(call(MAIN, "CUSTODY_GET", new Custody.Player(player)), Custody.View.class)
                    .transfer().payload());
            assertEquals("STALE", call(MAIN, "CUSTODY_RECOVERY_PROVE", observation).code());
            assertEquals("UNPROVEN", call(MAIN, "CUSTODY_DISCARD_COMMIT", command).code());
            assertTrue(Protocol.read(call(MAIN, "CUSTODY_ROUTE", new Custody.Player(player)), Custody.Route.class).allowed());
        }
    }

    @Test void aNewHoldInvalidatesEveryProofAndCommitFromThePreviousPlan()throws Exception {
        try(var opened=new CustodyState(config())) {
            state=opened;UUID closure=escrow();assertTrue(call(MAIN,"CUSTODY_RECOVERY_PREPARE",new Custody.RecoveryRequest(player,closure,2)).accepted());var prior=inspect().plan();
            var observation=proof(prior,"UNSTAGED","b".repeat(64));assertTrue(call(MAIN,"CUSTODY_RECOVERY_PROVE",observation).accepted());
            var commit=new Custody.RecoveryCommit(player,closure,2,prior.planId());assertTrue(call(MAIN,"CUSTODY_RECOVERY_COMMIT",commit).accepted());
            assertTrue(call(MAIN,"CUSTODY_RECONCILE",new Custody.Evidence(player,closure,"New independent saved-image failure")).accepted());
            assertEquals("STALE",call(MAIN,"CUSTODY_RECOVERY_PROVE",observation).code());assertEquals("STALE",call(MAIN,"CUSTODY_RECOVERY_COMMIT",commit).code());
            assertTrue(call(MAIN,"CUSTODY_RECOVERY_PREPARE",new Custody.RecoveryRequest(player,closure,2)).accepted());
            assertNotEquals(prior.planId(),inspect().plan().planId());assertEquals(Custody.Phase.ESCROWED,inspect().heldPhase());
        }
    }
}
