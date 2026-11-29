package com.earthpol.siege.transfer.paper;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/** Deliver network completions to their player owner without an intermediate global tick. */
final class CustodyDispatch {
    private CustodyDispatch() { }
    @FunctionalInterface interface Owner {
        boolean schedule(Runnable action,Runnable retired);
    }
    static void deliver(Owner owner,Consumer<Runnable> global,Runnable action) {
        var delivered=new AtomicBoolean();
        Runnable once=()->{if(delivered.compareAndSet(false,true))action.run();};
        if(owner==null){global.accept(once);return;}
        Runnable fallback=()->global.accept(once);
        if(!owner.schedule(once,fallback))fallback.run();
    }
}
