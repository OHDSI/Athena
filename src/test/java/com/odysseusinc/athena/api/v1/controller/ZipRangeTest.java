package com.odysseusinc.athena.api.v1.controller;

import com.odysseusinc.athena.exceptions.LicenseException;
import com.odysseusinc.athena.exceptions.PermissionDeniedException;
import com.odysseusinc.athena.model.athena.DownloadBundle;
import com.odysseusinc.athena.model.security.AthenaUser;
import com.odysseusinc.athena.service.DownloadsHistoryService;
import com.odysseusinc.athena.service.VocabularyService;
import com.odysseusinc.athena.service.impl.UserService;
import com.odysseusinc.athena.service.writer.FileHelper;
import com.odysseusinc.athena.util.CDMVersion;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.io.RandomAccessFile;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class ZipRangeTest {
    private final UserService users = mock(UserService.class);
    private final VocabularyService vocabularies = mock(VocabularyService.class);
    private final FileHelper files = mock(FileHelper.class);
    private final DownloadsHistoryService history = mock(DownloadsHistoryService.class);
    private final DownloadsController downloads = new DownloadsController(history, files, users, vocabularies);
    private final DownloadBundle bundle = new DownloadBundle();
    private final String uuid = UUID.randomUUID().toString();
    private Path archive;

    @BeforeEach
    void prepare(@TempDir Path dir) throws Exception {
        archive = Files.writeString(dir.resolve("archive.zip"), "0123456789");
        bundle.setUuid(uuid);
        bundle.setId(42L);
        bundle.setUserId(801L);
        bundle.setCdmVersion(CDMVersion.V5);
        when(files.getZipPath(uuid)).thenReturn(archive.toString());
        when(vocabularies.getDownloadBundle(uuid)).thenReturn(bundle);
    }

    private MockHttpServletResponse fetch(String range, String validator) throws Exception {
        var request = new MockHttpServletRequest("GET", "/");
        if (range != null) {
            request.addHeader("Range", range);
        }
        if (validator != null) {
            request.addHeader("If-Range", validator);
        }
        var response = new MockHttpServletResponse();
        downloads.getZippedBundle(uuid, bundle.getDownloadKey(), request, response);
        return response;
    }

    @Test
    void headAndContinuationsDoNotAddHistory() throws Exception {
        var request = new MockHttpServletRequest("HEAD", "/");
        request.addHeader("Range", "bytes=3-");
        var metadata = new MockHttpServletResponse();
        downloads.getZippedBundle(uuid, bundle.getDownloadKey(), request, metadata);
        assertEquals(200, metadata.getStatus());
        assertEquals(10, metadata.getContentLengthLong());
        assertEquals(0, metadata.getContentAsByteArray().length);
        assertEquals("bytes", metadata.getHeader("Accept-Ranges"));
        assertNotNull(metadata.getHeader("ETag"));
        assertNotNull(metadata.getHeader("Last-Modified"));
        verifyNoInteractions(history);

        var first = fetch("bytes=0-3", metadata.getHeader("ETag"));
        assertEquals(206, first.getStatus());
        assertEquals("bytes 0-3/10", first.getHeader("Content-Range"));
        assertEquals(4, first.getContentLengthLong());
        assertEquals("0123", first.getContentAsString());
        var rest = fetch("bytes=4-", first.getHeader("ETag"));
        assertEquals(206, rest.getStatus());
        assertEquals("bytes 4-9/10", rest.getHeader("Content-Range"));
        assertEquals("456789", rest.getContentAsString());
        assertEquals(first.getHeader("Content-Disposition"), rest.getHeader("Content-Disposition"));
        assertEquals(first.getHeader("ETag"), rest.getHeader("ETag"));
        assertEquals("private, no-store", rest.getHeader("Cache-Control"));
        assertEquals("789", fetch("bytes=-3", metadata.getHeader("Last-Modified")).getContentAsString());
        assertEquals("89", fetch("Bytes=8-999", null).getContentAsString());
        verify(history).updateStatistics(bundle, 801L);
        verifyNoMoreInteractions(history);
    }

    @Test
    void replacedArchiveAndWeakValidatorsRestartFromZero() throws Exception {
        String tag = fetch(null, null).getHeader("ETag");
        Files.writeString(archive, "abcdefghij");
        Files.setLastModifiedTime(archive, FileTime.fromMillis(1000));
        var restarted = fetch("bytes=5-", tag);
        assertEquals(200, restarted.getStatus());
        assertNotEquals(tag, restarted.getHeader("ETag"));
        assertNull(restarted.getHeader("Content-Range"));
        assertEquals("abcdefghij", restarted.getContentAsString());
        assertEquals(200, fetch("bytes=5-", "W/" + restarted.getHeader("ETag")).getStatus());
    }

    @Test
    void invalidAndUnsatisfiableRangesDoNotStreamOrAddHistory() throws Exception {
        for (String value : new String[]{"bytes=-0", "bytes=10-", "bytes=7-4", "bytes=oops", "bytes=999999999999999999999-"}) {
            var response = fetch(value, null);
            assertEquals(416, response.getStatus(), value);
            assertEquals("bytes */10", response.getHeader("Content-Range"));
            assertEquals(0, response.getContentAsByteArray().length);
        }
        verifyNoInteractions(history);
    }

    @Test
    void unsupportedRangeUnitsAndMultipleRangesFallBackToTheFullArchive() throws Exception {
        for (String value : new String[]{"items=0-1", "bytes=1-2,5-6"}) {
            var response = fetch(value, null);
            assertEquals(200, response.getStatus());
            assertNull(response.getHeader("Content-Range"));
            assertEquals("0123456789", response.getContentAsString());
        }
    }

    @Test
    void resumeCanSeekBeyondTwoGiB() throws Exception {
        long offset = 1L << 31;
        try (var file = new RandomAccessFile(archive.toFile(), "rw")) {
            file.seek(offset);
            file.writeBytes("end");
        }
        var response = fetch("bytes=" + offset + "-", null);
        assertEquals("bytes 2147483648-2147483650/2147483651", response.getHeader("Content-Range"));
        assertEquals("end", response.getContentAsString());
        verifyNoInteractions(history);
    }

    @Test
    void signedInBrowserAndS2sKeepTheirRespectiveLicenseHolders() throws Exception {
        var caller = new AthenaUser(802L);
        when(users.currentUserExists()).thenReturn(true);
        when(users.getCurrentUser()).thenReturn(caller);
        var request = new MockHttpServletRequest("GET", "/");
        request.addHeader("Range", "bytes=5-");
        var browser = new MockHttpServletResponse();
        downloads.getZippedBundle(uuid, null, request, browser);
        assertEquals("56789", browser.getContentAsString());
        verify(vocabularies).checkBundleVocabularies(42L, 801L);
        var client = new ApiDownloadController(downloads);
        var response = new MockHttpServletResponse();
        client.getZippedBundle(uuid, request, response);
        assertEquals(206, response.getStatus());
        assertEquals("56789", response.getContentAsString());
        verify(vocabularies).checkBundleVocabularies(42L, 802L);
        verify(vocabularies, times(2)).checkBundleAndSharedUser(caller, bundle);
        doThrow(LicenseException.class).when(vocabularies).checkBundleVocabularies(42L, 802L);
        var denied = new MockHttpServletResponse();
        assertThrows(PermissionDeniedException.class, () -> client.getZippedBundle(uuid, request, denied));
        assertNull(denied.getHeader("ETag"));
        verifyNoInteractions(history);
    }
}
