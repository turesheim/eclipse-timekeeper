package net.resheim.timekeeper.server;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Base64;
import java.util.HashSet;
import java.util.Optional;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.stream.IntStream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class RemarkableDeviceKeyTest {
    @TempDir Path storage;

    private Optional<String> load() {
        return new RemarkableDeviceKey(Optional.empty(), storage.toString()).value();
    }

    @Test void firstUseAcrossReplicasAndRestartSharesOnlyOnePrivateKey() throws Exception {
        var ready = new CyclicBarrier(8);
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var readers = IntStream.range(0, ready.getParties()).mapToObj(i -> executor.submit(() -> {
                ready.await();
                return load().orElseThrow();
            })).toList();
            var values = new HashSet<String>();
            for (var reader : readers) values.add(reader.get());
            assertEquals(1, values.size());
            assertTrue(values.contains(load().orElseThrow()));
        }
        var directory = storage.resolve(".remarkable");
        var file = directory.resolve("device.key");
        assertEquals("rwx------", PosixFilePermissions.toString(Files.getPosixFilePermissions(directory)));
        assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(file)));
        assertEquals(32, Files.size(file));
        assertArrayEquals(Files.readAllBytes(file), Base64.getDecoder().decode(load().orElseThrow()));
        try (var files = Files.list(directory)) { assertEquals(1, files.count()); }
        assertNotEquals(load(), new RemarkableDeviceKey(Optional.empty(), storage.resolve("other").toString()).value());
    }

    @Test void explicitConfigurationNeverFallsBackToDisk() {
        var supplied = Optional.of(Base64.getEncoder().encodeToString(new byte[32]));
        assertEquals(supplied, new RemarkableDeviceKey(supplied, storage.toString()).value());
        assertTrue(new RemarkableDeviceKey(Optional.of("bad"), storage.toString()).value().isEmpty());
        assertFalse(Files.exists(storage.resolve(".remarkable")));
        assertNotEquals(supplied, load());
        assertEquals(supplied, new RemarkableDeviceKey(supplied, storage.toString()).value());
    }

    @Test void refusesDamagedOrPublicFilesWithoutReplacingThem() throws IOException {
        assertTrue(load().isPresent());
        var file = storage.resolve(".remarkable/device.key");
        Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-r--r--"));
        assertTrue(load().isEmpty());
        Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-------"));
        for (int size : new int[]{0, 31, 33}) {
            Files.write(file, new byte[size]);
            assertTrue(load().isEmpty());
            assertEquals(size, Files.size(file));
        }
    }

    @Test void refusesLinksAndRecoversAfterStorageIsRepaired() throws IOException {
        var manager = new RemarkableDeviceKey(Optional.empty(), storage.toString());
        var outside = Files.createDirectory(storage.resolve("outside"));
        var directory = Files.createSymbolicLink(storage.resolve(".remarkable"), outside);
        assertTrue(manager.value().isEmpty());
        assertFalse(Files.exists(outside.resolve("device.key")));
        Files.delete(directory);
        Files.createDirectory(directory, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        var file = Files.createSymbolicLink(directory.resolve("device.key"), Files.write(outside.resolve("key"), new byte[32]));
        assertTrue(manager.value().isEmpty());
        assertTrue(Files.isSymbolicLink(file));
        Files.delete(file);
        assertTrue(manager.value().isPresent());
    }
}
