package net.resheim.timekeeper.server;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.Optional;
import java.util.Set;

import org.eclipse.microprofile.config.inject.ConfigProperty;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

/** One wrapping key per installation, separate from the database and all export generations. */
@ApplicationScoped
class RemarkableDeviceKey {
    private static final Set<PosixFilePermission> PRIVATE_DIR = PosixFilePermissions.fromString("rwx------");
    private static final Set<PosixFilePermission> PRIVATE_FILE = PosixFilePermissions.fromString("rw-------");
    private final Optional<String> configured;
    private final String storage;
    private String generated;

    @Inject RemarkableDeviceKey(@ConfigProperty(name = "timekeeper.remarkable.device-key") Optional<String> configured,
            @ConfigProperty(name = "timekeeper.account-archive.storage", defaultValue = "account-archives") String storage) {
        this.configured = configured;
        this.storage = storage;
    }

    synchronized Optional<String> value() {
        if (configured.isPresent()) return configured.filter(key -> RemarkableConnections.key(key) != null);
        if (generated != null) return Optional.of(generated);
        try {
            var root = Path.of(storage);
            var directory = root.resolve(".remarkable");
            if (Files.isSymbolicLink(root)) return Optional.empty();
            Files.createDirectories(directory, PosixFilePermissions.asFileAttribute(PRIVATE_DIR));
            if (!Files.isDirectory(directory, NOFOLLOW_LINKS)
                    || !Files.getPosixFilePermissions(directory, NOFOLLOW_LINKS).equals(PRIVATE_DIR)) return Optional.empty();
            var file = directory.resolve("device.key");
            if (Files.notExists(file, NOFOLLOW_LINKS)) publish(directory, file);
            if (!Files.isRegularFile(file, NOFOLLOW_LINKS)
                    || !Files.getPosixFilePermissions(file, NOFOLLOW_LINKS).equals(PRIVATE_FILE)) return Optional.empty();
            try (var input = Files.newInputStream(file, NOFOLLOW_LINKS)) {
                var bytes = input.readNBytes(33);
                if (bytes.length != 32) return Optional.empty();
                generated = Base64.getEncoder().encodeToString(bytes);
                return Optional.of(generated);
            }
        } catch (IOException | UnsupportedOperationException | SecurityException | IllegalArgumentException unavailable) {
            // Leave local disconnect available, and allow recovery after a transient storage failure.
            return Optional.empty();
        }
    }

    private static void publish(Path directory, Path file) throws IOException {
        var temp = Files.createTempFile(directory, ".device-", ".tmp", PosixFilePermissions.asFileAttribute(PRIVATE_FILE));
        try {
            var bytes = new byte[32];
            new SecureRandom().nextBytes(bytes);
            try (var channel = FileChannel.open(temp, StandardOpenOption.WRITE, NOFOLLOW_LINKS)) {
                var source = ByteBuffer.wrap(bytes);
                while (source.hasRemaining()) channel.write(source);
                channel.force(true);
            }
            // Publish the complete file without replacing a concurrent replica's key.
            try { Files.createLink(file, temp); }
            catch (FileAlreadyExistsException winner) { /* All replicas read the published file. */ }
        } finally {
            Files.deleteIfExists(temp);
        }
    }
}
