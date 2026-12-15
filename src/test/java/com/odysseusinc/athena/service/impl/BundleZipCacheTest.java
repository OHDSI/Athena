package com.odysseusinc.athena.service.impl;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.*;

class BundleZipCacheTest {
    private static final String KEY = "a".repeat(64);
    @TempDir Path store;

    @Test
    void sevenDayExpiryDoesNotSlideOrRemoveUserArchives() throws IOException {
        var cache = new BundleZipCache(store.toString());
        var original = archive();
        assertTrue(cache.publish(KEY, original));
        var data = store.resolve(".bundle-cache/" + KEY + ".bin");
        var copy = store.resolve("second.zip");
        Files.setLastModifiedTime(data, FileTime.from(Instant.now().minus(6, ChronoUnit.DAYS)));
        var created = Files.getLastModifiedTime(data);
        assertTrue(cache.restore(KEY, copy));
        assertEquals(created, Files.getLastModifiedTime(data));
        assertFalse(Files.isSameFile(data, copy));
        assertEquals(-1L, Files.mismatch(original, copy));
        Files.setLastModifiedTime(data, FileTime.from(Instant.now().minus(7, ChronoUnit.DAYS)));
        assertFalse(cache.restore(KEY, store.resolve("third.zip")));
        cache.clean();
        assertFalse(Files.exists(data));
        assertEquals(-1L, Files.mismatch(original, copy));
    }

    @Test
    void missingOrCorruptEntryCanBeReplacedAndSurvivesFirstOwnersArchive() throws IOException {
        var cache = new BundleZipCache(store.toString());
        var original = archive();
        var copy = store.resolve("second.zip");
        assertFalse(cache.restore(KEY, copy));
        assertTrue(cache.publish(KEY, original));
        assertFalse(cache.restore("different", copy));
        var data = store.resolve(".bundle-cache/" + KEY + ".bin");
        Files.delete(data);
        Files.writeString(data, "corrupt");
        assertFalse(cache.restore(KEY, copy));
        assertTrue(cache.publish(KEY, original));
        Files.delete(original);
        assertTrue(cache.restore(KEY, copy));
        assertEquals(-1L, Files.mismatch(data, copy));
    }

    private Path archive() throws IOException {
        var original = store.resolve("first.zip");
        try (var zip = new ZipOutputStream(Files.newOutputStream(original))) {
            zip.putNextEntry(new ZipEntry("CONCEPT.csv"));
            zip.write(42);
        }
        return original;
    }
}
