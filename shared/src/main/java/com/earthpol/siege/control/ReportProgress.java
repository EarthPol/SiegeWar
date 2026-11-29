package com.earthpol.siege.control;

import com.earthpol.siege.runtime.core.SiegeEngine;

import java.util.Objects;

/** Selects outbound reports without changing runtime checkpoints or coordinator receipt semantics. */
public final class ReportProgress {
    private ReportProgress() {}

    /** The baseline must be the last successfully acknowledged report, and must not survive a worker restart. */
    public static boolean requiresReport(Protocol.WorkerReport acknowledged, Protocol.WorkerReport current) {
        Objects.requireNonNull(current, "current");
        return acknowledged == null || missedWindow(acknowledged) != missedWindow(current)
                || !semantic(acknowledged).equals(semantic(current));
    }

    private static boolean missedWindow(Protocol.WorkerReport report) {
        return report.state() != null && report.state().missedBattle();
    }

    private static Protocol.WorkerReport semantic(Protocol.WorkerReport report) {
        SiegeEngine.State state = report.state();
        SiegeEngine.State gameplay = state == null ? null : new SiegeEngine.State(state.spec(), state.phase(), 0,
                state.battle(), state.grants(), state.captures(), state.controllers(), state.controllingSide(),
                state.reversals(), state.attackerPoints(), state.defenderPoints(), state.siegeBalance(),
                state.battlesCompleted(), state.results(), state.deathIds(), state.nextControlAtMillis(), 0,
                state.cancellationId());
        return new Protocol.WorkerReport(report.epoch(), report.status(), report.error(), gameplay);
    }
}
