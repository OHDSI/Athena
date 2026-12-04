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

package com.odysseusinc.athena.model.athena;

import com.fasterxml.jackson.annotation.JsonIgnore;
import java.util.UUID;
import com.google.common.base.MoreObjects;
import com.odysseusinc.athena.api.v1.controller.converter.vocabulary.ReleaseVocabularyVersionConverter;
import com.odysseusinc.athena.util.CDMVersion;
import com.odysseusinc.athena.util.DownloadBundleStatus;
import lombok.Getter;
import lombok.Setter;
import org.hibernate.annotations.BatchSize;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.FetchType;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.OneToMany;
import jakarta.persistence.SequenceGenerator;
import jakarta.persistence.Table;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import java.util.Date;
import java.util.List;
import java.util.stream.Collectors;

@Setter
@Getter
@Entity
@Table(name = "download_bundle")
public class DownloadBundle {
    @Id
    @SequenceGenerator(name = "download_bundle_pk_sequence", sequenceName = "download_bundle_seq", allocationSize = 1)
    @GeneratedValue(strategy = GenerationType.SEQUENCE, generator = "download_bundle_pk_sequence")
    private Long id;

    @JsonIgnore
    @Column(name = "download_key", nullable = false, updatable = false)
    private UUID downloadKey = UUID.randomUUID();

    @NotBlank
    @Column
    private String uuid;

    @NotNull
    @Column(name = "cdm_version")
    @Enumerated(EnumType.STRING)
    private CDMVersion cdmVersion;

    @Column
    private Date created;

    // All three collections are eager bags, and Hibernate cannot join-fetch more
    // than one bag in a single query (MultipleBagFetchException), so it resolves them with a
    // separate select per collection per bundle: loading a user's download history issued
    // 3n+1 queries. @BatchSize makes it fetch up to 50 bundles' worth of each collection in
    // one IN-list instead, which is the fix that works for all three at once. Where a single
    // path is hot enough to matter, a fetch join is still better — see
    // DownloadHistoryRepository.findForStatistics.
    @BatchSize(size = 50)
    @OneToMany(fetch = FetchType.EAGER, mappedBy = "downloadBundle", targetEntity = SavedFile.class)
    private List<SavedFile> files;

    @Column(name = "user_id")
    private Long userId;

    // Hibernate 6 removed @LazyCollection; LazyCollectionOption.FALSE meant eager,
    // so the equivalent is fetch = EAGER on the association itself.
    @BatchSize(size = 50)
    @OneToMany(mappedBy = "downloadBundle", targetEntity = DownloadItem.class, fetch = FetchType.EAGER)
    private List<DownloadItem> vocabularies;

    @BatchSize(size = 50)
    @OneToMany(mappedBy = "bundle", targetEntity = DownloadShare.class, fetch = FetchType.EAGER)
    private List<DownloadShare> downloadShares;

    @Column
    private String name;

    @Deprecated /// it old version that used only to set current release version
    @Column(name = "release_version")
    private String releaseVersion;

    @NotNull
    @Column
    @Enumerated(EnumType.STRING)
    private DownloadBundleStatus status;

    @Column(name = "vocabulary_version")
    private Integer vocabularyVersion;

    @Column(name = "delta_version")
    private Integer deltaVersion;

    @Column(name = "delta")
    private boolean delta;

    @Column(name = "generation_started_at")
    private Date generationStartedAt;

    @Column(name = "generation_heartbeat_at")
    private Date generationHeartbeatAt;

    @Column(name = "generation_worker")
    private String generationWorker;

    @Column(name = "generation_attempts", nullable = false)
    private int generationAttempts;

    @Column(name = "generation_failure")
    private String generationFailure;

    private boolean cpt4;

    public DownloadBundle() {
    }

    public DownloadBundle(String uuid, CDMVersion cdmVersion, Date created, Long userId, String name, String releaseVersion, DownloadBundleStatus status, Integer vocabularyVersion, Integer deltaVersion, boolean delta) {
        this.uuid = uuid;
        this.cdmVersion = cdmVersion;
        this.created = created;
        this.userId = userId;
        this.name = name;
        this.releaseVersion = releaseVersion;
        this.status = status;
        this.vocabularyVersion = vocabularyVersion;
        this.deltaVersion = deltaVersion;
        this.delta = delta;
    }

    public boolean isArchived() {

        return DownloadBundleStatus.ARCHIVED == status;
    }

    public List<Integer> getVocabularyV4Ids() {

        return vocabularies.stream().map(each -> each.getVocabularyConversion().getIdV4())
                .collect(Collectors.toList());
    }

    public List<DownloadItem> getVocabulariesWithoutOmopReq() {

        return vocabularies.stream()
                .filter(item -> !item.getVocabularyConversion().getOmopReqValue())
                .collect(Collectors.toList());
    }

    public String formattedReleaseVersion() {
        return ReleaseVocabularyVersionConverter.fromOldToNew(releaseVersion);
    }

    public String formattedVocabularyVersion() {
        return ReleaseVocabularyVersionConverter.toNewFormat(vocabularyVersion);
    }

    public String formattedDeltaVersion() {
        return ReleaseVocabularyVersionConverter.toNewFormat(deltaVersion);
    }

    @Override
    public String toString() {

        return MoreObjects.toStringHelper(this)
                .add("id", id)
                .add("uuid", uuid)
                .add("cdmVersion", cdmVersion)
                .add("created", created)
                .add("files", files)
                .add("userId", userId)
                .add("vocabularies", vocabularies)
                .add("downloadShares", downloadShares)
                .add("name", name)
                .add("cpt4", cpt4)
                .add("status", status)
                .add("releaseVersion", releaseVersion)
                .toString();
    }
}
