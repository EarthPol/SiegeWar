package com.earthpol.siege.transfer.paper;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class DurabilityProvidersTest {
    @Test void offlineLeasesUseTheRegisteredProviderAndRefuseDisabledProviders()throws Exception {
        var enabled=new AtomicBoolean(true);var player=java.util.UUID.randomUUID();var calls=new AtomicInteger();
        var provider=new DurabilityAdapter() {
            public String compatibilityId(){return "test:offline";}
            public String checkpoint(Checkpoint checkpoint){throw new AssertionError("Lease acquisition must not save");}
            public OfflinePlayer openOffline(java.util.UUID id)throws IOException {
                assertEquals(player,id);calls.incrementAndGet();throw new IOException("Missing final data");
            }
        };
        var guarded=DurabilityProviders.guarded(provider,enabled::get);
        assertEquals("Missing final data",assertThrows(IOException.class,()->guarded.openOffline(player)).getMessage());
        enabled.set(false);assertEquals("Storage checkpoint provider is disabled",assertThrows(IOException.class,()->guarded.openOffline(player)).getMessage());
        assertEquals(1,calls.get());
    }
    @Test void retirementUsesTheRegisteredProviderAndRefusesDisabledProvider() throws Exception {
        var enabled = new AtomicBoolean(true);
        var siege = java.util.UUID.randomUUID();
        var directory = java.nio.file.Path.of("siege_" + siege);
        var provider = new DurabilityAdapter() {
            public String compatibilityId(){return "test:retirement";}
            public String checkpoint(Checkpoint checkpoint){throw new AssertionError("Retirement delegates its own boundary");}
            public String retireWorld(java.util.UUID id, java.nio.file.Path path) {
                assertEquals(siege, id); assertEquals(directory, path); return "verified-retirement";
            }
        };
        var guarded = DurabilityProviders.guarded(provider, enabled::get);
        assertEquals("verified-retirement", guarded.retireWorld(siege, directory));
        enabled.set(false);
        assertThrows(IOException.class, () -> guarded.retireWorld(siege, directory));
    }
    @Test void healthPollingForwardsStickyFailuresAndRefusesDisabledProviders() throws Exception {
        var enabled=new AtomicBoolean(true);
        var healthCalls=new AtomicInteger();
        var provider=new DurabilityAdapter() {
            public String compatibilityId(){return "test:acknowledged";}
            public String checkpoint(Checkpoint checkpoint){throw new AssertionError("Health polling must not save storage");}
            public void checkHealth() throws IOException {
                if(healthCalls.incrementAndGet()>1)throw new IOException("Asynchronous player publication failed");
            }
        };
        var guarded=DurabilityProviders.guarded(provider,enabled::get);
        guarded.checkHealth();
        assertEquals("Asynchronous player publication failed",assertThrows(IOException.class,guarded::checkHealth).getMessage());
        enabled.set(false);
        assertEquals("Storage checkpoint provider is disabled",assertThrows(IOException.class,guarded::checkHealth).getMessage());
        assertEquals(2,healthCalls.get());
    }
}
