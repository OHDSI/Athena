package com.odysseusinc.athena.service.impl;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectWriter;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.odysseusinc.athena.api.v1.controller.dto.DownloadHistoryDTO;
import com.odysseusinc.athena.repositories.athena.DownloadStatisticsRepository;
import com.odysseusinc.athena.repositories.athena.DownloadStatisticsRepository.Filter;
import com.odysseusinc.athena.service.writer.FileHelper;
import com.odysseusinc.athena.util.extractor.DownloadHistoryExtractor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static com.odysseusinc.athena.repositories.athena.DownloadStatisticsRepository.PAGE_SIZE;

@Service
public class DownloadStatisticsService {
    public record Page(List<DownloadHistoryDTO> records, int page, boolean hasNext) {}

    private static final ObjectWriter JSON = new ObjectMapper().registerModule(new JavaTimeModule())
            .disable(SerializationFeature.FLUSH_AFTER_WRITE_VALUE).writerFor(DownloadHistoryDTO.class);
    private final DownloadStatisticsRepository repository;
    private final char separator;
    private final FileHelper files;

    public DownloadStatisticsService(DownloadStatisticsRepository repository,
                                     @Value("${csv.separator:;}") char separator, FileHelper files) {
        this.repository = repository;
        this.separator = separator;
        this.files = files;
    }

    public Page page(Filter filter, int page) throws IOException {
        var rows = new ArrayList<DownloadHistoryDTO>(PAGE_SIZE + 1);
        repository.forEach(filter, page, rows::add);
        boolean hasNext = rows.size() > PAGE_SIZE;
        if (hasNext) {
            rows.removeLast();
        }
        return new Page(rows, page, hasNext);
    }

    public void writeJson(Filter filter, OutputStream output) throws IOException {
        try (var writer = JSON.writeValuesAsArray(output)) {
            repository.forEach(filter, null, writer::write);
        }
    }

    public void generateCSV(Filter filter, OutputStream output) throws IOException {
        // Stage to disk so the cursor closes before network transfer and failed queries
        // cannot send a truncated CSV. Keep spreadsheet formula protection enabled.
        var path = Path.of(files.getTempPath(UUID.randomUUID().toString()));
        var extractor = new DownloadHistoryExtractor();
        try {
            try (var writer = new AthenaCSVWriter(path.toString(), separator, true)) {
                writer.writeNext(new String[]{"vocabulary", "date", "user", "email", "organization"});
                repository.forEach(filter, null, row -> writer.writeNext(extractor.fields(row)));
            }
            Files.copy(path, output);
        } finally {
            Files.deleteIfExists(path);
        }
    }
}
