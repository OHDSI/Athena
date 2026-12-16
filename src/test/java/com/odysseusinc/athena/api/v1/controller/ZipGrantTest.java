package com.odysseusinc.athena.api.v1.controller;

import com.odysseusinc.athena.exceptions.PermissionDeniedException;
import com.odysseusinc.athena.model.athena.DownloadBundle;
import com.odysseusinc.athena.model.athena.DownloadShare;
import com.odysseusinc.athena.model.security.AthenaUser;
import com.odysseusinc.athena.service.DownloadsHistoryService;
import com.odysseusinc.athena.service.VocabularyService;
import com.odysseusinc.athena.service.impl.UserService;
import com.odysseusinc.athena.service.writer.FileHelper;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class ZipGrantTest {
    private final UserService users = mock(UserService.class);
    private final VocabularyService vocabularies = mock(VocabularyService.class);
    private final FileHelper files = mock(FileHelper.class);
    private final DownloadsHistoryService history = mock(DownloadsHistoryService.class);
    private final DownloadsController downloads = new DownloadsController(history, files, users, vocabularies);

    @Test
    void regrantIssuesANewKeyAndPreservesOtherGrants() {
        AthenaUser owner = new AthenaUser(1L);
        AthenaUser alice = new AthenaUser(2L);
        alice.setEmail("alice@example.invalid");
        AthenaUser bob = new AthenaUser(3L);
        bob.setEmail("bob@example.invalid");
        DownloadBundle bundle = new DownloadBundle();
        String uuid = UUID.randomUUID().toString();
        bundle.setId(42L);
        bundle.setUserId(owner.getId());
        bundle.setUuid(uuid);
        var firstAlice = new DownloadShare(bundle, alice.getEmail(), owner);
        var retained = new DownloadShare(bundle, bob.getEmail(), owner);
        when(vocabularies.getDownloadBundle(uuid)).thenReturn(bundle);
        bundle.setDownloadShares(List.of(firstAlice, retained));
        when(users.getCurrentUser()).thenReturn(alice);
        assertEquals(firstAlice.getDownloadKey(), downloads.resolveLegacyLink(uuid).getBody().get("access"));

        bundle.setDownloadShares(List.of(retained));
        assertThrows(PermissionDeniedException.class, () -> downloads.resolveLegacyLink(uuid));
        var newAlice = new DownloadShare(bundle, alice.getEmail(), owner);
        bundle.setDownloadShares(List.of(newAlice, retained));
        assertThrows(PermissionDeniedException.class, () -> downloads.getZippedBundle(
                uuid, firstAlice.getDownloadKey(), new MockHttpServletRequest(), new MockHttpServletResponse()));
        assertEquals(newAlice.getDownloadKey(), downloads.resolveLegacyLink(uuid).getBody().get("access"));
        when(users.getCurrentUser()).thenReturn(bob);
        assertEquals(retained.getDownloadKey(), downloads.resolveLegacyLink(uuid).getBody().get("access"));
        when(users.getCurrentUser()).thenReturn(owner);
        assertEquals(bundle.getDownloadKey(), downloads.resolveLegacyLink(uuid).getBody().get("access"));
        verifyNoInteractions(files, history);
    }

    @Test
    void legacyUrlRequiresSignInAndRemembersWhichBundleWasRequested() throws Exception {
        String uuid = UUID.randomUUID().toString();
        var api = new MockHttpServletResponse();
        downloads.getZippedBundle(uuid, null, new MockHttpServletRequest(), api);
        assertEquals(401, api.getStatus());
        var browser = new MockHttpServletResponse();
        var request = new MockHttpServletRequest();
        request.addHeader("Accept", "text/html");
        downloads.getZippedBundle(uuid, null, request, browser);
        assertEquals(302, browser.getStatus());
        assertEquals("/vocabulary/download-history/open/" + uuid, browser.getHeader("Location"));
        verifyNoInteractions(vocabularies, history, files);
    }
}
