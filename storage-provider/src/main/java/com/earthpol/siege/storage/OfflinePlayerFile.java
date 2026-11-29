package com.earthpol.siege.storage;

import java.io.IOException;
import java.nio.file.*;
import java.util.UUID;

/** An offline lease never falls back to an old save or overwrites a file changed since it was loaded. */
final class OfflinePlayerFile {
    private static final long MAX_BYTES=16L*1024*1024;
    private final Path file;
    private String fingerprint;

    OfflinePlayerFile(Path directory,UUID player)throws IOException {
        Path root=directory.toAbsolutePath().normalize();file=root.resolve(player+".dat");
        if(!file.getParent().equals(root) || Files.isSymbolicLink(root) || Files.isSymbolicLink(file)
                || !Files.isRegularFile(file,LinkOption.NOFOLLOW_LINKS) || Files.size(file)==0 || Files.size(file)>MAX_BYTES)
            throw new IOException("Final offline player data is missing, invalid, or outside the supported size limit");
        fingerprint=ReceiptStore.hash(file);
    }
    Path path(){return file;}
    void unchanged()throws IOException {
        if(Files.isSymbolicLink(file) || !Files.isRegularFile(file,LinkOption.NOFOLLOW_LINKS)
                || !fingerprint.equals(ReceiptStore.hash(file)))throw new IOException("Offline player data changed during its custody lease");
    }
    void published()throws IOException {fingerprint=ReceiptStore.hash(file);}
}
