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

package com.odysseusinc.athena.repositories.athena;

import com.odysseusinc.athena.model.athena.DownloadBundle;
import java.util.Date;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import jakarta.persistence.PersistenceContext;

import com.odysseusinc.athena.util.DownloadBundleStatus;
import org.springframework.data.domain.Sort;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

@Repository
public interface DownloadBundleRepository extends JpaRepository<DownloadBundle, Long> {

    @Query(nativeQuery = true, value = "SELECT * FROM download_bundle WHERE id = :id FOR UPDATE")
    DownloadBundle lockForShareChange(@Param("id") long id);

    @Query(nativeQuery = true, value = "SELECT user_id FROM download_bundle WHERE id = :id")
    Long getUserId(@Param("id") Long bundleId);

    @Transactional
    @Modifying
    @Query(nativeQuery = true, value = "UPDATE download_bundle SET status = 'ARCHIVED' WHERE uuid = :uuid AND status <> 'GENERATING'")
    int archiveByUuid(@Param("uuid") String uuid);

    @Query(nativeQuery = true, value = "SELECT * FROM download_bundle WHERE created < :before AND status NOT IN ('GENERATING', 'ARCHIVED')")
    Set<DownloadBundle> findBefore(@Param("before") Date before);

    List<DownloadBundle> findByUserId(Long userId, Sort sort);

    DownloadBundle findByUuid(String uuid);

    List<DownloadBundle> findByStatus(DownloadBundleStatus status);

    boolean existsByStatus(DownloadBundleStatus status);

    @Query(nativeQuery = true, value = """
            SELECT b.*
            FROM download_bundle b
            LEFT JOIN bundle_queue_turn t ON t.user_id = b.user_id
            WHERE b.status = 'PENDING'
            ORDER BY t.last_claim NULLS FIRST, b.created, b.id
            LIMIT 1 FOR UPDATE OF b SKIP LOCKED
            """)
    Optional<DownloadBundle> findNextPendingForUpdate();

    // Take both types of lock through the same EntityManager that changes queue state.
    @Query(nativeQuery = true, value = "SELECT id FROM users WHERE id = :id FOR NO KEY UPDATE")
    long lockOwner(@Param("id") long ownerId);

    @Query(nativeQuery = true, value = "SELECT 1 FROM pg_advisory_xact_lock(:lockId)")
    int lockClaims(@Param("lockId") long lockId);

    @Query(nativeQuery = true, value = """
            SELECT EXISTS (SELECT 1 FROM bundle_warmup WHERE heartbeat >= :since)
            """)
    boolean warmupActive(@Param("since") Date since);

    @Modifying
    @Query(nativeQuery = true, value = """
            UPDATE bundle_warmup SET worker = :worker, heartbeat = now()
            WHERE completed_key IS DISTINCT FROM :key
            """)
    int claimWarmup(@Param("worker") String worker, @Param("key") String key);

    @Modifying
    @Query(nativeQuery = true, value = "UPDATE bundle_warmup SET heartbeat = now() WHERE worker = :worker AND heartbeat >= :since")
    int renewWarmup(@Param("worker") String worker, @Param("since") Date since);

    @Modifying
    @Query(nativeQuery = true, value = """
            UPDATE bundle_warmup SET worker = NULL, heartbeat = NULL,
                completed_key = coalesce(:key, completed_key) WHERE worker = :worker
            """)
    int finishWarmup(@Param("worker") String worker, @Param("key") String key);

    @Modifying
    @Query(nativeQuery = true, value = """
            INSERT INTO bundle_queue_turn (user_id, last_claim)
            SELECT id, nextval('bundle_queue_claim_seq') FROM users WHERE id = :id
            ON CONFLICT (user_id) DO UPDATE SET last_claim = EXCLUDED.last_claim
            """)
    void recordClaim(@Param("id") long ownerId);

    @Query(nativeQuery = true, value = """
            SELECT count(*) FROM download_bundle
            WHERE user_id = :ownerId AND status IN ('PENDING', 'GENERATING')
            """)
    long countOutstanding(@Param("ownerId") long ownerId);

    @Modifying
    @Query(nativeQuery = true, value = """
            UPDATE download_bundle SET status = 'PENDING', generation_started_at = NULL,
                generation_heartbeat_at = NULL, generation_worker = NULL,
                generation_failure = NULL, generation_attempts = 0
            WHERE id = :id AND user_id = :ownerId AND status = 'ARCHIVED'
            """)
    int restoreArchived(@Param("id") long id, @Param("ownerId") long ownerId);

    @Transactional
    @Modifying
    @Query(nativeQuery = true, value = """
            UPDATE download_bundle
            SET generation_heartbeat_at = :heartbeat
            WHERE id = :bundleId
              AND status = 'GENERATING'
              AND generation_worker = :workerId
            """)
    int heartbeatGenerating(@Param("bundleId") long bundleId,
                            @Param("workerId") String workerId,
                            @Param("heartbeat") Date heartbeat);

    @Transactional
    @Modifying
    @Query(nativeQuery = true, value = """
            UPDATE download_bundle
            SET status = 'READY', cpt4 = :cpt4,
                generation_heartbeat_at = :finishedAt,
                generation_worker = NULL,
                generation_failure = NULL
            WHERE id = :bundleId
              AND status = 'GENERATING'
              AND generation_worker = :workerId
            """)
    int markReadyGenerating(@Param("bundleId") long bundleId, @Param("cpt4") boolean cpt4,
                            @Param("workerId") String workerId,
                            @Param("finishedAt") Date finishedAt);

    @Transactional
    @Modifying
    @Query(nativeQuery = true, value = """
            UPDATE download_bundle
            SET status = 'FAILED',
                generation_heartbeat_at = :finishedAt,
                generation_worker = NULL,
                generation_failure = :failure
            WHERE id = :bundleId
              AND status = 'GENERATING'
              AND generation_worker = :workerId
            """)
    int markFailedGenerating(@Param("bundleId") long bundleId,
                             @Param("workerId") String workerId,
                             @Param("finishedAt") Date finishedAt,
                             @Param("failure") String failure);

    @Transactional
    @Modifying
    @Query(nativeQuery = true, value = """
            UPDATE download_bundle
            SET status = 'PENDING',
                generation_started_at = NULL,
                generation_heartbeat_at = NULL,
                generation_worker = NULL
            WHERE status = 'GENERATING'
              AND generation_heartbeat_at < :staleBefore
              AND generation_attempts < :maxAttempts
            """)
    int requeueStaleGenerating(@Param("staleBefore") Date staleBefore,
                               @Param("maxAttempts") int maxAttempts);

    @Transactional
    @Modifying
    @Query(nativeQuery = true, value = """
            UPDATE download_bundle
            SET status = 'FAILED',
                generation_failure = 'Generation interrupted too many times',
                generation_worker = NULL
            WHERE status = 'GENERATING'
              AND generation_heartbeat_at < :staleBefore
              AND generation_attempts >= :maxAttempts
            """)
    int failExhaustedGenerating(@Param("staleBefore") Date staleBefore,
                                @Param("maxAttempts") int maxAttempts);
}
