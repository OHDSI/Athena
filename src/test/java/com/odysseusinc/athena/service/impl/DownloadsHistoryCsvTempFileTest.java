/*
 *
 * Copyright 2026 Odysseus Data Services, Inc. (EPAM Systems company)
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
 * Created: August 14, 2026
 *
 */

package com.odysseusinc.athena.service.impl;

import com.odysseusinc.athena.repositories.athena.DownloadStatisticsRepository;
import com.odysseusinc.athena.service.writer.FileHelper;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Path;

import static org.junit.Assert.*;
import static org.mockito.Mockito.*;

public class DownloadsHistoryCsvTempFileTest {
    @Rule public TemporaryFolder store = new TemporaryFolder();
    private final DownloadStatisticsRepository repository = mock(DownloadStatisticsRepository.class);
    private final ByteArrayOutputStream output = new ByteArrayOutputStream();

    private DownloadStatisticsService service() {
        return new DownloadStatisticsService(repository, ';', new FileHelper() {
            @Override
            public String getTempPath(String uuid) {
                return Path.of(store.getRoot().getPath(), uuid).toString();
            }
        });
    }

    @Test
    public void failedExportLeavesNoPartialFileOrResponse() throws IOException {
        doThrow(new IOException("read failed")).when(repository).forEach(isNull(), isNull(), any());
        assertThrows(IOException.class, () -> service().generateCSV(null, output));
        assertEquals(0, output.size());
        assertEquals(0, store.getRoot().list().length);
    }

    @Test
    public void successfulExportCleansUpAfterCopy() throws IOException {
        service().generateCSV(null, output);
        assertTrue(output.size() > 0);
        assertEquals(0, store.getRoot().list().length);
    }
}
