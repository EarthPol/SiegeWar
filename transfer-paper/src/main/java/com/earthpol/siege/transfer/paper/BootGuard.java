package com.earthpol.siege.transfer.paper;

import com.earthpol.siege.runtime.persistence.AtomicJsonStore;
import java.io.IOException;
import java.nio.file.Path;
import java.util.Optional;
import java.util.UUID;

/** A dirty restart is a world rollback hazard, so it quarantines the entire backend. */
public final class BootGuard implements AutoCloseable {
    private static final UUID ID = UUID.nameUUIDFromBytes("siege-custody-backend-guard-v1".getBytes(java.nio.charset.StandardCharsets.UTF_8));
    public record State(boolean clean, UUID bootId, long changedAtMillis, String detail, String checkpointReceipt) {}
    private final AtomicJsonStore<State> store;
    private final Path directory;
    private volatile boolean quarantined;
    private final UUID bootId = UUID.randomUUID();
    private boolean running;
    public BootGuard(Path directory) throws IOException {
        store = new AtomicJsonStore<>(directory, State.class);
        this.directory = directory.toAbsolutePath().normalize();
        quarantined = store.load(ID).map(s -> !s.clean()).orElse(false);
    }
    public boolean quarantined() { return quarantined; }
    /** A real provider must verify the previous complete backend image before this boot writes storage. */
    public Optional<DurabilityAdapter.Recovery> recover(DurabilityAdapter provider) throws IOException {
        if (!quarantined || running) return Optional.empty();
        Optional<DurabilityAdapter.Recovery> proof = provider.recoveryCheckpoint();
        if (proof.isEmpty()) return proof;
        DurabilityAdapter.Recovery recovery = proof.orElseThrow();
        if (recovery.receipt() == null || recovery.receipt().isBlank() || recovery.receipt().length() > 256)
            throw new IOException("Storage recovery lacks a positively verified checkpoint receipt");
        store.save(ID, new State(false, bootId, System.currentTimeMillis(),
                "Previous backend checkpoint verified; player ownership remains frozen", recovery.receipt()));
        quarantined = false;
        running = true;
        return proof;
    }
    public void begin() throws IOException {
        if(quarantined)throw new IOException("Unclean backend evidence must be reconciled offline");
        if(!running) {
            store.save(ID,new State(false,bootId,System.currentTimeMillis(),"Backend custody enabled",null));
            running=true;
        }
    }
    public void cleanCheckpoint(boolean settled,String receipt) throws IOException {
        requireSettled(settled);
        if(receipt==null || receipt.isBlank() || receipt.length()>256)throw new IOException("Positive shutdown receipt is required");
        if(running)store.save(ID, new State(true, bootId, System.currentTimeMillis(), "All players and worlds checkpointed synchronously",receipt));
    }
    private void requireSettled(boolean settled) throws IOException {
        if (quarantined || !settled || !running) throw new IOException("Unresolved custody evidence prevents a clean shutdown receipt");
    }
    /** Prepare before plugin disable closes its JAR. The final native callback uses JDK classes only. */
    public ShutdownAcknowledgment prepareCleanCheckpoint(boolean settled) throws IOException {
        requireSettled(settled);
        State current=store.load(ID).orElseThrow(()->new IOException("Backend guard is missing"));
        if(current.clean() || !bootId.equals(current.bootId()))throw new IOException("Backend guard does not belong to this dirty boot");
        Path target=directory.resolve(ID+".json");
        return new ShutdownAcknowledgment(target,java.nio.file.Files.readAllBytes(target),bootId.toString());
    }
    /** No Gson, plugin resource lookup, or uninitialized plugin helper is used after preparation. */
    public static final class ShutdownAcknowledgment {
        private final Path target;
        private final byte[] expected;
        private final String boot;
        private boolean acknowledged;
        private ShutdownAcknowledgment(Path target,byte[] expected,String boot) {
            this.target=target;this.expected=expected;this.boot=boot;
        }
        public synchronized void acknowledge(String receipt) throws IOException {
            if(acknowledged)throw new IOException("Shutdown receipt was already acknowledged");
            if(receipt==null || receipt.isBlank() || receipt.length()>256)throw new IOException("Positive shutdown receipt is required");
            checkPath(target);
            if(!java.util.Arrays.equals(expected,java.nio.file.Files.readAllBytes(target)))throw new IOException("Backend guard changed after shutdown preparation");
            String payload="{\"clean\":true,\"bootId\":\""+boot+"\",\"changedAtMillis\":"+System.currentTimeMillis()
                    +",\"detail\":\"All affected players and native storage checkpointed\",\"checkpointReceipt\":"+quote(receipt)+"}";
            byte[] bytes=payload.getBytes(java.nio.charset.StandardCharsets.UTF_8);
            String checksum;
            try {checksum=java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(bytes));}
            catch(java.security.NoSuchAlgorithmException error){throw new IOException("SHA-256 is unavailable",error);}
            String envelope="{\"schemaVersion\":1,\"recordId\":\""+target.getFileName().toString().replace(".json","")
                    +"\",\"checksum\":\""+checksum+"\",\"payload\":\""+java.util.Base64.getEncoder().encodeToString(bytes)+"\"}";
            Path temporary=target.resolveSibling("."+target.getFileName()+".shutdown-"+java.util.UUID.randomUUID());
            try(var channel=java.nio.channels.FileChannel.open(temporary,java.nio.file.StandardOpenOption.CREATE_NEW,
                    java.nio.file.StandardOpenOption.WRITE,java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
                var buffer=java.nio.ByteBuffer.wrap(envelope.getBytes(java.nio.charset.StandardCharsets.UTF_8));
                while(buffer.hasRemaining())channel.write(buffer);
                channel.force(true);
            }
            checkPath(target);
            if(!java.util.Arrays.equals(expected,java.nio.file.Files.readAllBytes(target)))throw new IOException("Backend guard changed during shutdown acknowledgment");
            java.nio.file.Files.move(temporary,target,java.nio.file.StandardCopyOption.ATOMIC_MOVE,java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            acknowledged=true;
        }
        private static String quote(String text) {
            StringBuilder result=new StringBuilder("\"");
            for(int i=0;i<text.length();i++) {
                char value=text.charAt(i);
                if(value=='\\' || value=='\"')result.append('\\').append(value);
                else if(value<32)result.append(String.format(java.util.Locale.ROOT,"\\u%04x",(int)value));
                else result.append(value);
            }
            return result.append('\"').toString();
        }
        private static void checkPath(Path path)throws IOException {
            Path current=path.toAbsolutePath().normalize().getRoot();
            for(Path component:path.toAbsolutePath().normalize()) {
                current=current.resolve(component);
                var attributes=java.nio.file.Files.readAttributes(current,java.nio.file.attribute.BasicFileAttributes.class,java.nio.file.LinkOption.NOFOLLOW_LINKS);
                if(attributes.isSymbolicLink() || attributes.isOther() || !current.equals(current.toRealPath()))
                    throw new IOException("Redirected or special backend guard path is forbidden: "+current);
                var followed=java.nio.file.Files.readAttributes(current,java.nio.file.attribute.BasicFileAttributes.class);
                if(attributes.fileKey()!=null && followed.fileKey()!=null && !attributes.fileKey().equals(followed.fileKey()))
                    throw new IOException("Backend guard path changed: "+current);
            }
        }
    }
    @Override public void close() throws IOException { store.close(); }
}
