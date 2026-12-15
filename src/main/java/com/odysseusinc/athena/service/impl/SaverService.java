/*
 *
 * Copyright 2018 Odysseus Data Services, inc.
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
 * Authors: Pavel Grafkin, Vitaly Koulakov, Maria Pozhidaeva
 * Created: April 4, 2018
 *
 */

package com.odysseusinc.athena.service.impl;

import com.odysseusinc.athena.model.athena.DownloadBundle;
import com.odysseusinc.athena.service.saver.ISaver;
import com.odysseusinc.athena.service.writer.FileHelper;
import com.odysseusinc.athena.service.writer.ZipWriter;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.io.BufferedOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.zip.ZipOutputStream;

/** Write only archive bytes. History and file records belong to the requesting bundle. */
@Service
@RequiredArgsConstructor
public class SaverService {
    private final FileHelper fileHelper;
    private final ZipWriter zipWriter;

    public void write(Path path, DownloadBundle bundle, List<?> ids,
                      List<? extends ISaver> savers, Runnable leaseCheck) throws Exception {
        try (var zos = new ZipOutputStream(new BufferedOutputStream(Files.newOutputStream(path)))) {
            for (ISaver saver : savers) {
                leaseCheck.run();
                saver.save(zos, bundle, ids);
            }
            leaseCheck.run();
            zipWriter.addExtraFiles(zos, bundle);
        } finally {
            fileHelper.deleteTempDirectory(bundle.getUuid());
        }
    }
}
