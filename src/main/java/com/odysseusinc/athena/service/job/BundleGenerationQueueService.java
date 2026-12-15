package com.odysseusinc.athena.service.job;

import com.odysseusinc.athena.exceptions.BundleQueueFullException;
import com.odysseusinc.athena.model.athena.DownloadBundle;
import com.odysseusinc.athena.model.athena.SavedFile;
import com.odysseusinc.athena.repositories.athena.DownloadBundleRepository;
import com.odysseusinc.athena.repositories.athena.SavedFileRepository;
import com.odysseusinc.athena.util.DownloadBundleStatus;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.Instant;
import java.util.Date;
import java.util.List;
import java.util.Optional;

import static com.odysseusinc.athena.util.DownloadBundleStatus.GENERATING;

/**
 * Durable queue state for CPU-heavy bundle packaging.
 *
 * <p>The PostgreSQL advisory lock serializes claims across every application instance. The
 * row lock prevents another claimant from selecting the same bundle and the GENERATING check
 * deliberately limits the whole deployment to one active archive at a time.</p>
 */
@Service
public class BundleGenerationQueueService {

    private static final long CLAIM_LOCK_ID = 0x415448454e41424cL;
    private static final int MAX_FAILURE_LENGTH = 1000;

    private final DownloadBundleRepository repository;
    private final SavedFileRepository files;

    @Value("${bundle.worker.max-attempts:3}")
    private int maxAttempts;

    @Value("${bundle.worker.stale-after:PT5M}")
    private Duration staleAfter;

    @Value("${bundle.queue.max-outstanding-per-user:3}")
    private int maxOutstandingPerUser;

    public BundleGenerationQueueService(DownloadBundleRepository repository, SavedFileRepository files) {
        this.files = files;
        this.repository = repository;
    }

    /** Hold the owner's row lock until the caller commits its new PENDING bundle. */
    @Transactional(transactionManager = "athenaTransactionManager", propagation = Propagation.MANDATORY)
    public void reserveSlot(long ownerId) {
        repository.lockOwner(ownerId);
        if (repository.countOutstanding(ownerId) >= maxOutstandingPerUser) {
            throw new BundleQueueFullException(maxOutstandingPerUser);
        }
    }

    @Transactional(transactionManager = "athenaTransactionManager")
    public void restoreArchived(long bundleId, long ownerId) {
        repository.lockOwner(ownerId);
        if (repository.restoreArchived(bundleId, ownerId) == 1
                && repository.countOutstanding(ownerId) > maxOutstandingPerUser) {
            // Rolling back also restores the original archived state.
            throw new BundleQueueFullException(maxOutstandingPerUser);
        }
    }

    @Transactional(transactionManager = "athenaTransactionManager")
    public Optional<Claim> claimNext(String workerId) {

        if (!acquireClaimLock()) {
            return Optional.empty();
        }

        return repository.findNextPendingForUpdate().map(bundle -> claim(bundle, workerId));
    }

    @Transactional(transactionManager = "athenaTransactionManager", propagation = Propagation.REQUIRES_NEW)
    public void heartbeat(long bundleId, String workerId) {

        if (repository.heartbeatGenerating(bundleId, workerId, new Date()) != 1) {
            throw new IllegalStateException("Bundle generation lease is no longer owned by this worker");
        }
    }

    @Transactional(transactionManager = "athenaTransactionManager", propagation = Propagation.REQUIRES_NEW)
    public void markReady(DownloadBundle bundle, String workerId, List<String> names) {

        if (repository.markReadyGenerating(bundle.getId(), bundle.isCpt4(), workerId, new Date()) != 1) {
            throw new IllegalStateException("Bundle generation lease is no longer owned by this worker");
        }
        // A hit and a fresh export must publish the same file metadata, even on retry.
        files.deleteByDownloadBundleId(bundle.getId());
        files.saveAll(names.stream().map(name -> {
            SavedFile file = new SavedFile();
            file.setRealName(name);
            file.setDownloadBundle(bundle);
            return file;
        }).toList());
    }

    @Transactional(transactionManager = "athenaTransactionManager", propagation = Propagation.REQUIRES_NEW)
    public boolean markFailed(long bundleId, String workerId, Throwable failure) {

        return repository.markFailedGenerating(
                bundleId, workerId, new Date(), summarize(failure)) == 1;
    }

    @Transactional(transactionManager = "athenaTransactionManager")
    public int recoverStaleJobs() {

        Date staleBefore = Date.from(Instant.now().minus(staleAfter));
        int failed = repository.failExhaustedGenerating(staleBefore, maxAttempts);
        int requeued = repository.requeueStaleGenerating(staleBefore, maxAttempts);
        return failed + requeued;
    }

    @Transactional(transactionManager = "athenaTransactionManager")
    public boolean tryWarmup(String worker, String key) {
        return acquireClaimLock() && !repository.existsByStatus(DownloadBundleStatus.PENDING)
                && repository.claimWarmup(worker, key) == 1;
    }

    @Transactional(transactionManager = "athenaTransactionManager")
    public void renewWarmup(String worker) {
        if (repository.renewWarmup(worker, Date.from(Instant.now().minus(staleAfter))) != 1) {
            throw new IllegalStateException("Default bundle lease lost");
        }
    }

    @Transactional(transactionManager = "athenaTransactionManager")
    public void finishWarmup(String worker, String completedKey) {
        repository.finishWarmup(worker, completedKey);
    }

    private boolean acquireClaimLock() {

        repository.lockClaims(CLAIM_LOCK_ID);
        return !repository.existsByStatus(GENERATING)
                && !repository.warmupActive(Date.from(Instant.now().minus(staleAfter)));
    }

    private Claim claim(DownloadBundle bundle, String workerId) {

        Date now = new Date();
        bundle.setStatus(GENERATING);
        bundle.setGenerationStartedAt(now);
        bundle.setGenerationHeartbeatAt(now);
        bundle.setGenerationWorker(workerId);
        bundle.setGenerationAttempts(bundle.getGenerationAttempts() + 1);
        bundle.setGenerationFailure(null);
        repository.save(bundle);
        repository.recordClaim(bundle.getUserId());
        return new Claim(bundle.getId(), workerId);
    }

    private String summarize(Throwable failure) {

        String message = failure.getClass().getSimpleName() + ": "
                + Optional.ofNullable(failure.getMessage()).orElse("No detail");
        message = message.replace('\n', ' ').replace('\r', ' ');
        return message.substring(0, Math.min(message.length(), MAX_FAILURE_LENGTH));
    }

    public record Claim(long bundleId, String workerId) {
    }
}
