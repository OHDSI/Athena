/*
 *
 * Copyright 2020 Odysseus Data Services, inc.
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 *
 * Company: Odysseus Data Services, Inc.
 * Product Owner/Architecture: Gregory Klebanov
 * Authors: Alexandr Cumarav
 * Created: March 24, 2020
 *
 */

package com.odysseusinc.athena.api.v1.controller;


import com.odysseusinc.athena.exceptions.LicenseException;
import com.odysseusinc.athena.exceptions.PermissionDeniedException;
import com.odysseusinc.athena.model.security.AthenaUser;
import com.odysseusinc.athena.model.athena.DownloadShare;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.util.UriComponentsBuilder;
import java.util.Map;
import java.util.UUID;
import com.odysseusinc.athena.exceptions.NotExistException;
import com.odysseusinc.athena.model.athena.DownloadBundle;
import com.odysseusinc.athena.service.DownloadsHistoryService;
import com.odysseusinc.athena.service.VocabularyService;
import com.odysseusinc.athena.service.impl.UserService;
import com.odysseusinc.athena.service.writer.FileHelper;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.apache.commons.io.IOUtils;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import jakarta.servlet.http.HttpServletResponse;
import java.io.FileInputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

import static java.lang.System.currentTimeMillis;

@Tag(name = "DownloadsController")
@RestController
@RequestMapping("/api/v1/vocabularies")
public class DownloadsController {

    private final DownloadsHistoryService downloadsHistoryService;
    private final FileHelper fileHelper;
    private final UserService userService;
    private final VocabularyService vocabularyService;

    public DownloadsController(DownloadsHistoryService downloadsHistoryService, FileHelper fileHelper, UserService userService, VocabularyService vocabularyService) {

        this.downloadsHistoryService = downloadsHistoryService;
        this.fileHelper = fileHelper;
        this.userService = userService;
        this.vocabularyService = vocabularyService;
    }

    @Operation(summary = "Get vocabularies bundle zip.")
    @GetMapping(value = "/zip/{uuid}")
    public void getZippedBundle(
            @PathVariable("uuid") String uuid,
            @RequestParam(required = false) UUID access,
            @RequestHeader(value = "Accept", defaultValue = "") String accept,
            HttpServletResponse response) throws IOException {

        response.setHeader("Cache-Control", "private, no-store");
        response.setHeader("Referrer-Policy", "no-referrer");
        if (access != null) {
            DownloadBundle bundle = vocabularyService.getDownloadBundle(uuid);
            if (!access.equals(bundle.getDownloadKey()) && bundle.getDownloadShares().stream()
                    .noneMatch(share -> access.equals(share.getDownloadKey()))) {
                throw new PermissionDeniedException();
            }
            // Email grants delegate the owner's current licences for this archive.
            streamArchive(bundle, bundle.getUserId(), bundle.getUserId(), response);
            return;
        }

        if (!userService.currentUserExists()) {
            if (accept.contains("text/html")) {
                String path = UriComponentsBuilder.fromPath("/vocabulary/download-history/open")
                        .pathSegment(uuid).build().encode().toUriString();
                response.setStatus(HttpServletResponse.SC_FOUND);
                response.setHeader("Location", path);
            } else {
                response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
            }
            return;
        }
        DownloadBundle bundle = vocabularyService.getDownloadBundle(uuid);
        AthenaUser user = userService.getCurrentUser();
        vocabularyService.checkBundleAndSharedUser(user, bundle);
        streamArchive(bundle, bundle.getUserId(), user.getId(), response);
    }

    /** The browser signs in with a header, then navigates directly to the streamed ZIP. */
    @GetMapping("/zip-access/{uuid}")
    public ResponseEntity<Map<String, UUID>> resolveLegacyLink(@PathVariable String uuid) {
        DownloadBundle bundle = vocabularyService.getDownloadBundle(uuid);
        AthenaUser user = userService.getCurrentUser();
        UUID key = bundle.getUserId().equals(user.getId()) ? bundle.getDownloadKey()
                : bundle.getDownloadShares().stream()
                    .filter(share -> share.getUserEmail().equals(user.getEmail()))
                    .map(DownloadShare::getDownloadKey)
                    .findFirst().orElseThrow(PermissionDeniedException::new);
        requireLicences(bundle, bundle.getUserId());
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(Map.of("access", key));
    }

    void downloadForApiClient(String uuid, HttpServletResponse response) throws IOException {
        DownloadBundle bundle = vocabularyService.getDownloadBundle(uuid);
        AthenaUser user = userService.getCurrentUser();
        vocabularyService.checkBundleAndSharedUser(user, bundle);
        streamArchive(bundle, user.getId(), user.getId(), response);
    }

    private void requireLicences(DownloadBundle bundle, long licenceHolderId) {
        try {
            vocabularyService.checkBundleVocabularies(bundle.getId(), licenceHolderId);
        } catch (LicenseException ex) {
            throw new PermissionDeniedException("The required vocabulary licenses are no longer available.");
        }
    }

    private void streamArchive(DownloadBundle bundle, long licenceHolderId, long downloadUserId,
                               HttpServletResponse response) throws IOException {
        String uuid = bundle.getUuid();
        requireLicences(bundle, licenceHolderId);
        Path archive = Paths.get(fileHelper.getZipPath(uuid));
        if (!Files.isRegularFile(archive)) {
            throw new NotExistException("Download archive is no longer available", DownloadBundle.class);
        }
        downloadsHistoryService.updateStatistics(bundle, downloadUserId);

        String version = bundle.getCdmVersion().name().toLowerCase().replace(".", "_");
        String archiveName = String.format("vocabulary_download_%s_{%s}_%s.zip",
                version, uuid, currentTimeMillis());

        response.setContentType("application/zip");
        response.setHeader("Content-Disposition",
                "attachment; filename=" + archiveName);
        response.setContentLengthLong(Files.size(archive));
        try (FileInputStream is = new FileInputStream(archive.toFile())) {
            IOUtils.copy(is, response.getOutputStream());
        }
    }
}
