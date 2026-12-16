package com.odysseusinc.athena.api.v1.controller;

import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@Tag(name = "ApiVocabularyController")
@RestController
@RequestMapping("/api/s2s/vocabularies")
public class ApiDownloadController {
    private final DownloadsController downloads;

    public ApiDownloadController(DownloadsController downloads) {
        this.downloads = downloads;
    }

    @GetMapping("/zip/{uuid}")
    public void getZippedBundle(@PathVariable String uuid, HttpServletRequest request,
                                HttpServletResponse response) throws IOException {
        response.setHeader("Cache-Control", "private, no-store");
        downloads.downloadForApiClient(uuid, request, response);
    }
}
