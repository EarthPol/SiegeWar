package com.earthpol.siege.runtime.persistence;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonIOException;
import com.google.gson.Strictness;

import java.io.*;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.Channels;
import java.nio.channels.OverlappingFileLockException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.security.DigestInputStream;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/** One exclusively locked directory of checksummed, atomically replaced state records. */
public final class AtomicJsonStore<T> implements AutoCloseable {
    private static final int SCHEMA_VERSION = 1;
    private static final Set<String> ENVELOPE_FIELDS = Set.of("schemaVersion", "recordId", "checksum", "payload");
    private final Gson gson = new GsonBuilder().serializeNulls().setStrictness(Strictness.STRICT).create();
    private final Path directory;
    private final Class<T> stateType;
    private final FileChannel lockChannel;
    private final FileLock directoryLock;
    private final Map<UUID,String> validatedEnvelopes = new LinkedHashMap<>();
    private final Map<UUID,RecordStamp> validatedStamps = new LinkedHashMap<>();
    private final Validation validation;
    private boolean closed;

    /** Exclusive owners may reuse validation until the committed file identity or metadata changes. */
    public enum Validation { CONTENT_ON_SAVE, EXCLUSIVE_OWNER }

    public AtomicJsonStore(Path directory, Class<T> stateType) throws IOException {
        this(directory, stateType, Validation.CONTENT_ON_SAVE);
    }

    public AtomicJsonStore(Path directory, Class<T> stateType, Validation validation) throws IOException {
        this.directory = SafePaths.directory(directory, true);
        this.stateType = Objects.requireNonNull(stateType, "stateType");
        this.validation = Objects.requireNonNull(validation, "validation");
        Path lockPath = this.directory.resolve(".store.lock");
        SafePaths.checkAncestors(lockPath);
        FileChannel channel = FileChannel.open(lockPath, StandardOpenOption.CREATE, StandardOpenOption.WRITE,
                LinkOption.NOFOLLOW_LINKS);
        FileLock acquired = null;
        try {
            acquired = channel.tryLock();
            if (acquired == null) {
                throw new IOException("State directory is already locked: " + this.directory);
            }
        } catch (IOException | OverlappingFileLockException exception) {
            channel.close();
            throw new IOException("Cannot exclusively lock state directory: " + this.directory, exception);
        }
        this.lockChannel = channel;
        this.directoryLock = acquired;
    }

    public synchronized void save(UUID id, T state) throws IOException {
        ensureOpen();
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(state, "state");
        Path target = recordPath(id);
        Set<java.nio.file.attribute.PosixFilePermission> existingPermissions = null;
        // Never overwrite a corrupt record as an implicit reset.
        if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
            String known = validatedEnvelopes.get(id);
            RecordStamp current = validation == Validation.EXCLUSIVE_OWNER ? stamp(target) : null;
            boolean unchanged = current != null && current.equals(validatedStamps.get(id));
            if (!unchanged && (known == null || !known.equals(hashFile(target)))) read(id, target);
            if (target.getFileSystem().supportedFileAttributeViews().contains("posix"))
                existingPermissions = Files.getPosixFilePermissions(target, LinkOption.NOFOLLOW_LINKS);
        }
        Path payloadFile = directory.resolve("." + id + ".payload-" + UUID.randomUUID());
        Path temporary = directory.resolve("." + id + ".tmp-" + UUID.randomUUID());
        boolean payloadCreated = false, envelopeCreated = false;
        try {
            MessageDigest payloadDigest = digest();
            try (FileChannel channel = createPrivate(payloadFile)) {
                payloadCreated = true;
                try (Writer writer = new OutputStreamWriter(new DigestOutputStream(Channels.newOutputStream(channel), payloadDigest), StandardCharsets.UTF_8)) {
                    // Serialize once. The checksum and Base64 refer to these exact detached bytes.
                    gson.toJson(state, stateType, writer);
                } catch (JsonIOException error) {
                    if (error.getCause() instanceof IOException failure) throw failure;
                    throw error;
                }
            }
            String checksum = HexFormat.of().formatHex(payloadDigest.digest());
            MessageDigest envelopeDigest = digest();
            try (FileChannel channel = createPrivate(temporary)) {
                envelopeCreated = true;
                OutputStream output = new DigestOutputStream(Channels.newOutputStream(channel), envelopeDigest);
                output.write(("{\"schemaVersion\":" + SCHEMA_VERSION + ",\"recordId\":\"" + id
                        + "\",\"checksum\":\"" + checksum + "\",\"payload\":\"").getBytes(StandardCharsets.US_ASCII));
                try (InputStream input = Files.newInputStream(payloadFile, LinkOption.NOFOLLOW_LINKS);
                     OutputStream encoded = Base64.getEncoder().wrap(jsonBase64(output))) {
                    input.transferTo(encoded);
                }
                output.write(new byte[]{'"', '}'});
                output.flush();
                if (existingPermissions != null) Files.setPosixFilePermissions(temporary, existingPermissions);
                channel.force(true);
            }
            // AtomicMoveNotSupportedException is intentional: never substitute a non-atomic overwrite.
            Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            envelopeCreated = false;
            validatedEnvelopes.put(id, HexFormat.of().formatHex(envelopeDigest.digest()));
            rememberStamp(id, target);
        } finally {
            // Cleanup failure must not turn a durable commit into an apparent failed write.
            if (payloadCreated) removeTemporary(payloadFile);
            if (envelopeCreated) removeTemporary(temporary);
        }
    }

    public synchronized Optional<T> load(UUID id) throws IOException {
        ensureOpen();
        Path path = recordPath(Objects.requireNonNull(id, "id"));
        return Files.exists(path, LinkOption.NOFOLLOW_LINKS) ? Optional.of(read(id, path)) : Optional.empty();
    }

    /** Remove only the exact verified current record while holding the store's exclusive lock. */
    public synchronized void deleteIfMatching(UUID id, T expected) throws IOException {
        ensureOpen();
        Path path = recordPath(Objects.requireNonNull(id, "id"));
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) return;
        if (!Objects.equals(read(id, path), Objects.requireNonNull(expected, "expected")))
            throw new IOException("State record changed before removal: " + id);
        Files.delete(path);
        validatedEnvelopes.remove(id);
        validatedStamps.remove(id);
        forcePublication();
    }

    /** On filesystems that support directory fsync, order an atomic record publication before another store's unlink. */
    public synchronized void forcePublication() throws IOException {
        ensureOpen();
        SafePaths.checkAncestors(directory);
        if (!directory.getFileSystem().supportedFileAttributeViews().contains("posix")) return;
        try (var channel = FileChannel.open(directory, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
            channel.force(true);
        }
    }

    public synchronized Map<UUID, T> loadAll() throws IOException {
        ensureOpen();
        Map<UUID, T> states = new LinkedHashMap<>();
        try (var paths = Files.newDirectoryStream(directory, "*.json")) {
            for (Path path : paths) {
                String name = path.getFileName().toString();
                UUID id;
                try {
                    id = UUID.fromString(name.substring(0, name.length() - 5));
                    if (!name.equals(id + ".json")) {
                        throw new IllegalArgumentException("Non-canonical UUID");
                    }
                } catch (IllegalArgumentException exception) {
                    throw new IOException("Unexpected state record filename: " + path, exception);
                }
                states.put(id, read(id, path));
            }
        }
        return Map.copyOf(states);
    }

    private T read(UUID id, Path path) throws IOException {
        SafePaths.checkAncestors(path);
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("State record is not a regular file: " + path);
        }
        try {
            MessageDigest envelopeDigest = digest();
            JsonObject envelope;
            try (InputStream input = new DigestInputStream(Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS), envelopeDigest);
                 Reader reader = new InputStreamReader(input, StandardCharsets.UTF_8.newDecoder()
                         .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                         .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT))) {
                envelope = gson.fromJson(reader, JsonObject.class);
                if (reader.read() != -1) throw new IOException("Unexpected state envelope bytes: " + path);
            }
            if (envelope == null || !envelope.keySet().equals(ENVELOPE_FIELDS)
                    || !envelope.get("schemaVersion").isJsonPrimitive()
                    || !envelope.get("schemaVersion").getAsJsonPrimitive().isNumber()
                    || !"1".equals(envelope.get("schemaVersion").getAsString())
                    || !isString(envelope, "recordId") || !isString(envelope, "checksum")
                    || !isString(envelope, "payload")
                    || !id.toString().equals(envelope.get("recordId").getAsString())) {
                throw new IOException("Unsupported or invalid state envelope: " + path);
            }
            MessageDigest payloadDigest = digest();
            T state;
            try (InputStream encoded = asciiInput(envelope.get("payload").getAsString());
                 InputStream payload = new DigestInputStream(Base64.getDecoder().wrap(encoded), payloadDigest);
                 Reader reader = new InputStreamReader(payload, StandardCharsets.UTF_8.newDecoder()
                         .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                         .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT))) {
                state = gson.fromJson(reader, stateType);
                if (reader.read() != -1 || encoded.read() != -1)
                    throw new IOException("Unexpected state payload bytes: " + path);
            }
            if (!HexFormat.of().formatHex(payloadDigest.digest()).equals(envelope.get("checksum").getAsString()))
                throw new IOException("State checksum mismatch: " + path);
            if (state == null) {
                throw new IOException("Null state payload: " + path);
            }
            validatedEnvelopes.put(id, HexFormat.of().formatHex(envelopeDigest.digest()));
            rememberStamp(id, path);
            return state;
        } catch (JsonParseException | IllegalArgumentException | IllegalStateException | UnsupportedOperationException exception) {
            throw new IOException("Malformed state record retained for recovery: " + path, exception);
        }
    }

    private static boolean isString(JsonObject object, String field) {
        return object.get(field).isJsonPrimitive() && object.get(field).getAsJsonPrimitive().isString();
    }

    private void rememberStamp(UUID id, Path path) {
        if (validation != Validation.EXCLUSIVE_OWNER) return;
        try {
            RecordStamp stamp = stamp(path);
            if (stamp != null) validatedStamps.put(id, stamp); else validatedStamps.remove(id);
        } catch (IOException exception) { validatedStamps.remove(id); }
    }

    private static RecordStamp stamp(Path path) throws IOException {
        BasicFileAttributes attributes = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (!attributes.isRegularFile()) throw new IOException("State record is not a regular file: " + path);
        // Without inode identity and a change-time clock, use the default byte validation instead.
        if (attributes.fileKey() == null || !path.getFileSystem().supportedFileAttributeViews().contains("unix")) return null;
        FileTime changed = (FileTime) Files.getAttribute(path, "unix:ctime", LinkOption.NOFOLLOW_LINKS);
        return new RecordStamp(attributes.fileKey(), attributes.size(), attributes.lastModifiedTime(), changed);
    }

    private record RecordStamp(Object fileKey, long size, FileTime modified, FileTime changed) { }

    /** Decode directly from the envelope string without another full-sized ASCII byte array. */
    private static InputStream asciiInput(String value) {
        return new InputStream() {
            private int position;
            @Override public int read() throws IOException {
                if (position == value.length()) return -1;
                char next = value.charAt(position++);
                if (next > 127) throw new IOException("Non-ASCII state payload");
                return next;
            }
        };
    }

    private Path recordPath(UUID id) throws IOException {
        SafePaths.checkAncestors(directory);
        Path path = directory.resolve(id + ".json");
        SafePaths.checkAncestors(path);
        return path;
    }

    static void writeForced(Path path, byte[] bytes) throws IOException {
        try (FileChannel channel = FileChannel.open(path, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE,
                LinkOption.NOFOLLOW_LINKS)) {
            ByteBuffer buffer = ByteBuffer.wrap(bytes);
            while (buffer.hasRemaining()) {
                channel.write(buffer);
            }
            channel.force(true);
        }
    }

    static String sha256(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("SHA-256 is required by the Java runtime", exception);
        }
    }

    private static MessageDigest digest() {
        try { return MessageDigest.getInstance("SHA-256"); }
        catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException("SHA-256 is required by the Java runtime", impossible); }
    }

    private static String hashFile(Path path) throws IOException {
        SafePaths.checkAncestors(path);
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) throw new IOException("State record is not a regular file: " + path);
        MessageDigest digest = digest();
        try (InputStream input = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)) {
            byte[] buffer = new byte[64 * 1024];
            for (int count; (count = input.read(buffer)) != -1;) digest.update(buffer, 0, count);
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    private static FileChannel createPrivate(Path path) throws IOException {
        Set<java.nio.file.OpenOption> options = Set.of(StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
        return path.getFileSystem().supportedFileAttributeViews().contains("posix")
                ? FileChannel.open(path, options, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")))
                : FileChannel.open(path, options);
    }

    /** Base64 contains no JSON controls; preserve Gson's HTML-safe escaping of its final '=' padding. */
    private static OutputStream jsonBase64(OutputStream output) {
        return new FilterOutputStream(output) {
            private final byte[] escapedEquals = "\\u003d".getBytes(StandardCharsets.US_ASCII);
            @Override public void write(int value) throws IOException {
                if (value == '=') out.write(escapedEquals); else out.write(value);
            }
            @Override public void write(byte[] bytes, int offset, int length) throws IOException {
                int start = offset;
                for (int index = offset; index < offset + length; index++) if (bytes[index] == '=') {
                    if (index > start) out.write(bytes, start, index - start);
                    out.write(escapedEquals); start = index + 1;
                }
                if (start < offset + length) out.write(bytes, start, offset + length - start);
            }
            @Override public void close() throws IOException { flush(); }
        };
    }

    private static void removeTemporary(Path path) {
        try { Files.deleteIfExists(path); } catch (IOException | SecurityException ignored) { /* Retain only this private orphan if cleanup is unavailable. */ }
    }

    private void ensureOpen() throws IOException {
        if (closed || !directoryLock.isValid()) {
            throw new IOException("State store is closed or no longer locked");
        }
    }

    @Override
    public synchronized void close() throws IOException {
        if (!closed) {
            closed = true;
            try {
                directoryLock.release();
            } finally {
                lockChannel.close();
            }
        }
    }
}
