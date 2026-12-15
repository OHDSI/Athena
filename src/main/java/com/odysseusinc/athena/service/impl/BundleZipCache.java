package com.odysseusinc.athena.service.impl;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.DigestOutputStream;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.UUID;
import java.util.regex.Pattern;
import java.util.zip.ZipFile;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;
import static java.nio.file.StandardCopyOption.ATOMIC_MOVE;
import static java.nio.file.StandardCopyOption.REPLACE_EXISTING;
import static java.nio.file.StandardOpenOption.CREATE_NEW;

/** Private immutable artifacts. Only per-request UUID files are served by DownloadsController. */
@Slf4j
@Component
class BundleZipCache {
    private static final Duration TTL = Duration.ofDays(7);
    private static final Pattern CACHE_FILE = Pattern.compile(
            "[0-9a-f]{64}[.](bin|sha256)|[0-9a-f-]{36}[.](hash[.])?tmp");
    private final Path directory;

    BundleZipCache(@Value("${files.store.path}") String root) {
        this.directory = Path.of(root, ".bundle-cache");
    }

    boolean restore(String key, Path partial) {
        Path data = directory.resolve(key + ".bin");
        Path checksum = directory.resolve(key + ".sha256");
        try {
            if (!Files.isRegularFile(data, NOFOLLOW_LINKS) || !Files.isRegularFile(checksum, NOFOLLOW_LINKS)
                    || expired(data)) {
                return false;
            }
            // Independent inode and fresh mtime for the host's age-based user ZIP cleanup.
            String expected = Files.readString(checksum);
            if (!digest(data, Files.newOutputStream(partial)).equals(expected)) {
                throw new IOException("Cached archive checksum mismatch");
            }
            try (var zip = new ZipFile(partial.toFile())) {
                if (zip.size() == 0) {
                    throw new IOException("Empty cached archive");
                }
            }
            return true;
        } catch (IOException e) {
            log.warn("ZIP cache read failed, regenerating", e);
            return false;
        }
    }

    boolean publish(String key, Path partial) {
        String attempt = UUID.randomUUID().toString();
        Path data = directory.resolve(attempt + ".tmp");
        Path checksum = directory.resolve(attempt + ".hash.tmp");
        try {
            Files.createDirectories(directory);
            try {
                String hash = stage(partial, data);
                Files.writeString(checksum, hash, CREATE_NEW);
                Files.move(data, directory.resolve(key + ".bin"), ATOMIC_MOVE, REPLACE_EXISTING);
                Files.move(checksum, directory.resolve(key + ".sha256"), ATOMIC_MOVE, REPLACE_EXISTING);
                return true;
            } finally {
                Files.deleteIfExists(data);
                Files.deleteIfExists(checksum);
            }
        } catch (IOException | UnsupportedOperationException e) {
            log.warn("Could not retain ZIP in cache", e);
            return false;
        }
    }

    private String stage(Path partial, Path data) throws IOException {
        // A first export is already immutable. Removing either name leaves the other intact.
        try {
            Files.createLink(data, partial);
        } catch (UnsupportedOperationException | IOException e) {
            return digest(partial, Files.newOutputStream(data, CREATE_NEW));
        }
        return digest(data, OutputStream.nullOutputStream());
    }

    private String digest(Path source, OutputStream target) throws IOException {
        var hash = BundleCacheKey.sha256();
        try (var out = new DigestOutputStream(target, hash)) {
            Files.copy(source, out);
        }
        return HexFormat.of().formatHex(hash.digest());
    }

    private boolean expired(Path file) throws IOException {
        return !Files.getLastModifiedTime(file, NOFOLLOW_LINKS).toInstant().plus(TTL).isAfter(Instant.now());
    }

    void clean() {
        if (!Files.isDirectory(directory, NOFOLLOW_LINKS)) {
            return;
        }
        try (var entries = Files.list(directory)) {
            for (Path file : entries.toList()) {
                if (CACHE_FILE.matcher(file.getFileName().toString()).matches()
                        && Files.isRegularFile(file, NOFOLLOW_LINKS) && expired(file)) {
                    Files.deleteIfExists(file);
                }
            }
        } catch (IOException e) {
            log.warn("ZIP cache cleanup failed", e);
        }
    }
}
