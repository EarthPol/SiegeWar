package com.earthpol.siege.storage;

import java.io.IOException;

/** Each profile is an independently reviewed server implementation; hashes never authorize another fork. */
final class StorageProfiles {
    static final String PAPER="paper-1.21.8-55",CANVAS="canvas-26.2-941";
    private StorageProfiles() { }
    static String pin(String profile)throws IOException {
        return switch(profile) {
            case PAPER -> "paper-1.21.8-55:8d2d772fbf77210ede1ea670c262aa7c8f8ef7f31d8e86e14a37c20b4d36fd20";
            case CANVAS -> "canvas-26.2-941:3fc95dbfadb8c447035563f09a81951faf90f5e9a66062ca3f513041197a1ad3";
            default -> throw new IOException("Unknown exact storage implementation profile");
        };
    }
}
