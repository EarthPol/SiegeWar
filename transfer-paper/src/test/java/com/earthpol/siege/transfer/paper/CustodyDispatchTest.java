package com.earthpol.siege.transfer.paper;

import org.junit.jupiter.api.Test;
import java.util.ArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.jupiter.api.Assertions.*;

class CustodyDispatchTest {
    @Test void onlineCompletionSchedulesOnlyItsOwner() {
        var owner=new ArrayList<Runnable>();var global=new ArrayList<Runnable>();var count=new AtomicInteger();
        CustodyDispatch.deliver((action,retired)->{owner.add(action);return true;},global::add,count::incrementAndGet);
        assertEquals(1,owner.size());assertTrue(global.isEmpty());assertEquals(0,count.get());
        owner.getFirst().run();assertEquals(1,count.get());
    }
    @Test void offlineCompletionUsesGlobalOwner() {
        var global=new ArrayList<Runnable>();var count=new AtomicInteger();
        CustodyDispatch.deliver(null,global::add,count::incrementAndGet);
        assertEquals(1,global.size());assertEquals(0,count.get());global.getFirst().run();assertEquals(1,count.get());
    }
    @Test void RetiredOwnerAndRejectedScheduleCannotDeliverTwice() {
        var global=new ArrayList<Runnable>();var count=new AtomicInteger();
        CustodyDispatch.deliver((action,retired)->{retired.run();return false;},global::add,count::incrementAndGet);
        global.forEach(Runnable::run);assertEquals(1,count.get());
    }
}
