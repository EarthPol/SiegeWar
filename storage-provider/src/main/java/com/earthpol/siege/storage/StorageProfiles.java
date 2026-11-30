package com.earthpol.siege.storage;

import java.io.IOException;

/** Each profile is an independently reviewed server implementation; hashes never authorize another fork. */
final class StorageProfiles {
    static final String PAPER = "paper-1.21.8-55";
    static final String CANVAS = "canvas-26.2-941";
    static final String CANVAS_1048 = "canvas-26.3-1048";
    private StorageProfiles() { }

    static boolean isCanvas(String profile) {
        return CANVAS.equals(profile) || CANVAS_1048.equals(profile);
    }

    static String canvasForMinecraft(String minecraftVersion) {
        return switch (minecraftVersion) {
            case "26.2" -> CANVAS;
            case "26.3" -> CANVAS_1048;
            default -> null;
        };
    }

    static String canvasCheckpointDirectory(String profile) {
        return switch (profile) {
            case CANVAS -> "storage-checkpoints-region-v2";
            case CANVAS_1048 -> "storage-checkpoints-canvas-26.3-1048-region-v2";
            default -> throw new IllegalArgumentException("Unknown Canvas checkpoint profile");
        };
    }

    static String pin(String profile)throws IOException {
        return switch(profile) {
            case PAPER -> "paper-1.21.8-55:8d2d772fbf77210ede1ea670c262aa7c8f8ef7f31d8e86e14a37c20b4d36fd20";
            case CANVAS -> "canvas-26.2-941:3fc95dbfadb8c447035563f09a81951faf90f5e9a66062ca3f513041197a1ad3";
            case CANVAS_1048 -> "canvas-26.3-1048:ef1ee5685b63a47e3bb3d22bca96cff490e92476fb970877b8c106d334c4c329";
            default -> throw new IOException("Unknown exact storage implementation profile");
        };
    }
}
