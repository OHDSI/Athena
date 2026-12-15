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

import com.odysseusinc.athena.api.v1.controller.converter.UrlBuilder;
import com.odysseusinc.athena.api.v1.controller.converter.vocabulary.ReleaseVocabularyVersionConverter;
import com.odysseusinc.athena.exceptions.NotExistException;
import com.odysseusinc.athena.model.athena.DownloadBundle;
import com.odysseusinc.athena.model.athena.DownloadItem;
import com.odysseusinc.athena.model.athena.VocabularyConversion;
import com.odysseusinc.athena.model.security.AthenaUser;
import com.odysseusinc.athena.repositories.athena.DownloadBundleRepository;
import com.odysseusinc.athena.repositories.athena.VocabularyConversionRepository;
import com.odysseusinc.athena.service.DownloadBundleService.BundleType;
import com.odysseusinc.athena.service.DownloadBundleService;
import com.odysseusinc.athena.service.VocabularyReleaseVersionService;
import com.odysseusinc.athena.service.VocabularyService;
import com.odysseusinc.athena.service.job.BundleGenerationHeartbeat;
import com.odysseusinc.athena.service.job.BundleGenerationQueueService;
import com.odysseusinc.athena.service.mail.EmailService;
import com.odysseusinc.athena.service.saver.*;
import com.odysseusinc.athena.service.writer.FileHelper;
import com.odysseusinc.athena.util.CDMVersion;
import lombok.RequiredArgsConstructor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.zip.ZipFile;

@Service
@RequiredArgsConstructor
public class BundleGenerationService {
    private static final Logger LOGGER = LoggerFactory.getLogger(BundleGenerationService.class);

    private final DownloadBundleRepository downloadBundleRepository;
    private final DownloadBundleService downloadBundleService;
    private final EmailService emailService;
    private final FileHelper fileHelper;
    private final List<SaverV4> saversV4;
    private final List<SaverV5> saversV5;
    private final List<SaverV5History> saverV5Histories;
    private final List<SaverV5Delta> saverV5Deltas;
    private final UrlBuilder urlBuilder;
    private final VocabularyConversionRepository vocabularyConversionRepository;
    private final SaverService writer;
    private final VocabularyService vocabularyService;
    private final VocabularyReleaseVersionService versions;
    private final BundleCacheKey keys;
    private final BundleZipCache cache;
    @Value("${bundle.cache.pre-generate:true}")
    private boolean preGenerate;
    private final UserService userService;
    private final BundleGenerationQueueService queueService;
    private final BundleGenerationHeartbeat heartbeat;

    // Called only by the bundle worker when no user request was claimed.
    public void warmDefault() {
        cache.clean();
        if (!preGenerate || !keys.enabled()) {
            return;
        }
        Integer version = versions.getCurrent();
        List<Integer> defaults = vocabularyConversionRepository.defaultBundleIds();
        if (version == null || defaults.isEmpty()) {
            return;
        }
        DownloadBundle bundle = new DownloadBundle();
        bundle.setName("Default vocabularies");
        bundle.setUuid(UUID.randomUUID().toString());
        bundle.setCdmVersion(CDMVersion.V5);
        bundle.setVocabularyVersion(version);
        bundle.setReleaseVersion(ReleaseVocabularyVersionConverter.toOldFormat(version));
        List<String> ids = vocabularyConversionRepository.findIdsV5ByIdsV4(defaults);
        bundle.setCpt4(saversV5.stream().anyMatch(saver -> saver.containCpt4(ids)));
        var key = keys.resolve(bundle, BundleType.V5, defaults, ids);
        String worker = bundle.getUuid();
        if (key.isEmpty() || !queueService.tryWarmup(worker, key.get())) {
            return;
        }

        boolean complete = false;
        String partial = null;
        try (var lease = heartbeat.startWarmup(worker)) {
            partial = fileHelper.getPartialZipPath(worker, UUID.randomUUID().toString());
            Path path = Path.of(partial);
            boolean hit = cache.restore(key.get(), path);
            if (!hit) {
                writer.write(path, bundle, ids, saversV5, lease::check);
            }
            lease.check();
            queueService.renewWarmup(worker);
            if (versions.isCurrent(version) && key.equals(keys.resolve(bundle, BundleType.V5, defaults, ids))) {
                complete = hit || cache.publish(key.get(), path);
                if (complete) {
                    LOGGER.info("Default archive ready for v5 release [{}], [{}] vocabularies", version, ids.size());
                }
            }
        } catch (Exception failure) {
            LOGGER.warn("Default bundle generation failed, will retry when idle", failure);
        } finally {
            if (partial != null) {
                fileHelper.deletePartialZip(partial);
            }
            queueService.finishWarmup(worker, complete ? key.get() : null);
        }
    }

    private List<String> fileNames(Path path, List<? extends ISaver> savers) throws IOException {
        try (var zip = new ZipFile(path.toFile())) {
            return savers.stream().map(ISaver::fileName).filter(name -> zip.getEntry(name) != null).toList();
        }
    }

    public void generateBundle(long bundleId, String workerId) {

        DownloadBundle bundle = downloadBundleRepository.findById(bundleId)
                .orElseThrow(() -> new NotExistException(
                        "Cannot find bundle with id =" + bundleId, DownloadBundle.class));
        AthenaUser user = userService.get(bundle.getUserId());
        save(bundle, user, workerId);
    }

    private void save(DownloadBundle bundle, AthenaUser user, String workerId) {
        List<Integer> idV4s = bundle.getVocabularyV4Ids();
        long bundleId = bundle.getId();
        String partialZipPath = fileHelper.getPartialZipPath(
                bundle.getUuid(), UUID.randomUUID().toString());
        BundleGenerationHeartbeat.Lease lease = null;
        try {
            lease = heartbeat.start(bundleId, workerId);
            vocabularyService.checkBundleVocabularies(bundleId, bundle.getUserId());
            BundleType type = downloadBundleService.getType(bundle);
            downloadBundleService.validate(bundle, type);
            List<?> ids = getIds(bundle, idV4s);
            List<? extends ISaver> savers = getSavers(type);
            bundle.setCpt4(savers.stream().anyMatch(saver -> saver.containCpt4(ids)));
            Path partial = Path.of(partialZipPath);
            var key = keys.resolve(bundle, type, idV4s, ids);
            boolean hit = key.isPresent() && cache.restore(key.get(), partial);
            if (hit) {
                LOGGER.info("Reused ZIP for bundle [{}]", bundleId);
            } else {
                writer.write(partial, bundle, ids, savers, lease::check);
            }
            List<String> names = fileNames(partial, savers);
            lease.check();
            queueService.heartbeat(bundleId, workerId);
            if (key.isPresent()) {
                if (downloadBundleService.getType(bundle) != type || !key.equals(keys.resolve(bundle, type, idV4s, ids))) {
                    throw new IllegalStateException("Vocabulary inputs changed during bundle generation");
                }
                if (!hit) {
                    cache.publish(key.get(), partial);
                }
            }
            lease.check();
            queueService.heartbeat(bundleId, workerId);
            vocabularyService.checkBundleVocabularies(bundleId, bundle.getUserId());
            fileHelper.publishZip(bundle.getUuid(), partialZipPath);
            queueService.markReady(bundle, workerId, names);
            LOGGER.info("Vocabulary generation completed for bundle [{}]", bundleId);
        } catch (Exception ex) {
            fileHelper.deletePartialZip(partialZipPath);
            boolean failureRecorded = queueService.markFailed(bundleId, workerId, ex);
            LOGGER.error(ex.getMessage(), ex);
            if (failureRecorded) {
                emailService.sendFailedSaving(user);
            }
            return;
        } finally {
            if (lease != null) {
                lease.close();
            }
        }

        try {
            BundleType type = downloadBundleService.getType(bundle);
            final Map<String, String> includedVocabularies = bundle.getVocabularies().stream()
                    .map(DownloadItem::getVocabularyConversion)
                    .filter(vocab -> !vocab.getOmopReqValue())
                    .sorted(Comparator.comparing(VocabularyConversion::getIdV4))
                    .collect(Collectors.toMap(
                            VocabularyConversion::getIdV5,
                            VocabularyConversion::getName,
                            (existing, replacement) -> existing,
                            LinkedHashMap::new
                    ));
            sendEmail(bundle, user, type, includedVocabularies);
        } catch (Exception emailFailure) {
            // The archive is complete and downloadable; a notifier outage must not make it failed.
            LOGGER.error("Bundle [{}] is ready, but its completion email could not be queued",
                    bundleId, emailFailure);
        }
    }

    private List<? extends ISaver> getSavers(BundleType type) {
        switch (type) {
            case V4_5:
                return saversV4;
            case V5_HISTORIES:
                return saverV5Histories;
            case V5_DELTAS:
                return saverV5Deltas;
            default:
                return saversV5;
        }
    }

    private void sendEmail(DownloadBundle bundle, AthenaUser user, BundleType type, Map<String, String> includedVocabularies) {
        switch (type) {
            case V5_DELTAS:
                emailService.sendDeltaDownloadLink(user, bundle.getName(), urlBuilder.downloadVocabulariesLink(bundle.getUuid(), bundle.getDownloadKey()), bundle.getCdmVersion(),
                        includedVocabularies, bundle.formattedVocabularyVersion(), bundle.formattedDeltaVersion()
                );
                break;
            case V5_HISTORIES:
                emailService.sendVocabularyDownloadLink(user, bundle.getName(), urlBuilder.downloadVocabulariesLink(bundle.getUuid(), bundle.getDownloadKey()),
                        bundle.getCdmVersion(), includedVocabularies, bundle.formattedVocabularyVersion()
                );
                break;
            default:
                emailService.sendVocabularyDownloadLink(user, bundle.getName(), urlBuilder.downloadVocabulariesLink(bundle.getUuid(), bundle.getDownloadKey()),
                        bundle.getCdmVersion(), includedVocabularies, bundle.formattedReleaseVersion()
                );
                break;
        }
    }




    // TODO: Generics needs proper handling. We plan to eliminate the v4 version.
    private List<?> getIds(DownloadBundle bundle, List<Integer> idV4s) {
        switch (bundle.getCdmVersion()) {
            case V4_5:
                return idV4s;
            case V5:
                return vocabularyConversionRepository.findIdsV5ByIdsV4(idV4s);
        }
        throw new NotExistException("Unsupported CDM version: " + bundle.getCdmVersion(), CDMVersion.class);
    }
}
