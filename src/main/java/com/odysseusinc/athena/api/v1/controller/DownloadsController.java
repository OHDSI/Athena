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
import com.odysseusinc.athena.exceptions.NotExistException;
import com.odysseusinc.athena.exceptions.PermissionDeniedException;
import com.odysseusinc.athena.model.athena.DownloadBundle;
import com.odysseusinc.athena.model.athena.DownloadShare;
import com.odysseusinc.athena.model.security.AthenaUser;
import com.odysseusinc.athena.service.DownloadsHistoryService;
import com.odysseusinc.athena.service.VocabularyService;
import com.odysseusinc.athena.service.impl.UserService;
import com.odysseusinc.athena.service.writer.FileHelper;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.apache.commons.io.IOUtils;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpRange;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.util.UriComponentsBuilder;

import java.io.IOException;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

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
            HttpServletRequest request,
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
            streamArchive(bundle, bundle.getUserId(), bundle.getUserId(), request, response);
            return;
        }

        if (!userService.currentUserExists()) {
            String accept = request.getHeader(HttpHeaders.ACCEPT);
            if (accept != null && accept.contains("text/html")) {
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
        streamArchive(bundle, bundle.getUserId(), user.getId(), request, response);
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

    void downloadForApiClient(String uuid, HttpServletRequest request, HttpServletResponse response)
            throws IOException {
        DownloadBundle bundle = vocabularyService.getDownloadBundle(uuid);
        AthenaUser user = userService.getCurrentUser();
        vocabularyService.checkBundleAndSharedUser(user, bundle);
        streamArchive(bundle, user.getId(), user.getId(), request, response);
    }

    private void requireLicences(DownloadBundle bundle, long licenceHolderId) {
        try {
            vocabularyService.checkBundleVocabularies(bundle.getId(), licenceHolderId);
        } catch (LicenseException ex) {
            throw new PermissionDeniedException("The required vocabulary licenses are no longer available.");
        }
    }

    private void streamArchive(DownloadBundle bundle, long licenceHolderId, long downloadUserId,
                               HttpServletRequest request, HttpServletResponse response) throws IOException {
        requireLicences(bundle, licenceHolderId);
        Path archive = Path.of(fileHelper.getZipPath(bundle.getUuid()));
        try {
            var attributes = Files.readAttributes(archive, BasicFileAttributes.class);
            if (!attributes.isRegularFile()) {
                throw new NoSuchFileException(archive.toString());
            }
            try (FileChannel file = FileChannel.open(archive)) {
                // A restore publishes a new file under the same UUID by atomic rename.
                var opened = Files.readAttributes(archive, BasicFileAttributes.class);
                if (!Objects.equals(attributes.fileKey(), opened.fileKey())
                        || !attributes.lastModifiedTime().equals(opened.lastModifiedTime())
                        || attributes.size() != file.size()) {
                    throw new NoSuchFileException(archive.toString());
                }
                sendArchive(bundle, downloadUserId, request, response, file, attributes);
            }
        } catch (NoSuchFileException missing) {
            throw new NotExistException("Download archive is no longer available", DownloadBundle.class);
        }
    }

    private void sendArchive(DownloadBundle bundle, long downloadUserId, HttpServletRequest request,
                             HttpServletResponse response, FileChannel file, BasicFileAttributes attributes)
            throws IOException {
        long size = attributes.size();
        var modified = attributes.lastModifiedTime();
        var validators = new HttpHeaders();
        validators.setETag("\"" + bundle.getUuid() + "-" + size + "-" + modified.to(TimeUnit.NANOSECONDS) + "\"");
        validators.setLastModified(modified.toMillis());
        response.setHeader(HttpHeaders.ETAG, validators.getETag());
        response.setHeader(HttpHeaders.LAST_MODIFIED, validators.getFirst(HttpHeaders.LAST_MODIFIED));
        response.setHeader(HttpHeaders.ACCEPT_RANGES, "bytes");

        boolean head = "HEAD".equals(request.getMethod());
        HttpRange range;
        try {
            range = head ? null : singleRange(request, validators);
        } catch (IllegalArgumentException invalidRange) {
            unsatisfiable(response, size);
            return;
        }
        long start = range == null ? 0 : range.getRangeStart(size);
        long end = range == null ? size - 1 : range.getRangeEnd(size);
        if (range != null && start > end) {
            unsatisfiable(response, size);
            return;
        }

        // A continuation belongs to the original download, even after a process restart.
        if (!head && start == 0) {
            downloadsHistoryService.updateStatistics(bundle, downloadUserId);
        }
        if (range != null) {
            response.setStatus(HttpServletResponse.SC_PARTIAL_CONTENT);
            response.setHeader(HttpHeaders.CONTENT_RANGE, "bytes " + start + "-" + end + "/" + size);
        }
        String archiveName = String.format("vocabulary_download_%s_{%s}_%s.zip",
                bundle.getCdmVersion().name().toLowerCase().replace(".", "_"), bundle.getUuid(), modified.toMillis());
        response.setContentType("application/zip");
        response.setHeader(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=" + archiveName);
        long length = end - start + 1;
        response.setContentLengthLong(length);
        if (!head) {
            file.position(start);
            IOUtils.copyLarge(Channels.newInputStream(file), response.getOutputStream(), 0, length);
        }
    }

    private static HttpRange singleRange(HttpServletRequest request, HttpHeaders validators) {
        var values = request.getHeaders(HttpHeaders.RANGE).asIterator();
        if (!values.hasNext()) {
            return null;
        }
        String value = values.next();
        // Ignore unsupported units and multipart requests. Only a single byte range is streamed.
        if (values.hasNext() || value.contains(",") || !value.regionMatches(true, 0, "bytes=", 0, 6)) {
            return null;
        }
        var headers = new HttpHeaders();
        headers.set(HttpHeaders.RANGE, "bytes=" + value.substring(6));
        request.getHeaders(HttpHeaders.IF_RANGE).asIterator()
                .forEachRemaining(validator -> headers.add(HttpHeaders.IF_RANGE, validator));
        // A stale or weak If-Range validator requires a full restart.
        var ranges = HttpRange.resolveRanges(headers, validators);
        return ranges.isEmpty() ? null : ranges.getFirst();
    }

    private static void unsatisfiable(HttpServletResponse response, long size) {
        response.setStatus(HttpServletResponse.SC_REQUESTED_RANGE_NOT_SATISFIABLE);
        response.setHeader(HttpHeaders.CONTENT_RANGE, "bytes */" + size);
        response.setContentLengthLong(0);
    }
}
