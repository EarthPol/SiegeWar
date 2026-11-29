package com.earthpol.siege.coordinator;

import java.nio.file.Path;
import java.util.concurrent.CountDownLatch;

public final class CoordinatorMain {
    private CoordinatorMain() { }

    public static void main(String[] args) throws Exception {
        if (args.length != 0) {
            throw new IllegalArgumentException("Use SIEGE_COORDINATOR_CONFIG for the configuration file; no arguments accepted");
        }
        String configured = System.getenv("SIEGE_COORDINATOR_CONFIG");
        Path path = Path.of(configured == null || configured.isBlank() ? "coordinator.json" : configured);
        CoordinatorConfig config = CoordinatorConfig.load(path);
        CoordinatorServer server = new CoordinatorServer(config);
        CountDownLatch stopped = new CountDownLatch(1);
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            try {
                server.close();
            } catch (Exception exception) {
                System.err.println("Coordinator shutdown could not finish cleanly");
            } finally {
                stopped.countDown();
            }
        }, "siege-coordinator-shutdown"));
        server.start();
        System.out.println("Siege coordinator listening at " + server.address());
        stopped.await();
    }
}
