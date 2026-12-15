package com.odysseusinc.athena.service.job;

import com.odysseusinc.athena.exceptions.BundleQueueFullException;
import com.odysseusinc.athena.model.athena.DownloadBundle;
import com.odysseusinc.athena.repositories.athena.DownloadBundleRepository;
import com.odysseusinc.athena.repositories.athena.SavedFileRepository;
import com.odysseusinc.athena.util.DownloadBundleStatus;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Duration;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class BundleGenerationQueueServiceTest {

    @Mock
    private DownloadBundleRepository repository;

    @Mock
    private SavedFileRepository files;

    private BundleGenerationQueueService queue;

    @BeforeEach
    void setUp() {

        queue = new BundleGenerationQueueService(repository, files);
        ReflectionTestUtils.setField(queue, "maxOutstandingPerUser", 3);
        ReflectionTestUtils.setField(queue, "maxAttempts", 3);
        ReflectionTestUtils.setField(queue, "staleAfter", Duration.ofHours(6));
    }

    @Test
    void claimsSelectedBundleAndRecordsOwnership() {

        DownloadBundle bundle = bundle(42L, DownloadBundleStatus.PENDING);
        when(repository.findNextPendingForUpdate()).thenReturn(Optional.of(bundle));

        Optional<BundleGenerationQueueService.Claim> claimed = queue.claimNext("worker-a");

        assertEquals(Optional.of(new BundleGenerationQueueService.Claim(42L, "worker-a")), claimed);
        assertEquals(DownloadBundleStatus.GENERATING, bundle.getStatus());
        assertEquals("worker-a", bundle.getGenerationWorker());
        assertEquals(1, bundle.getGenerationAttempts());
        verify(repository).save(bundle);
        verify(repository).recordClaim(7L);
    }

    @Test
    void doesNotClaimAnotherBundleWhileOneIsGenerating() {

        when(repository.existsByStatus(DownloadBundleStatus.GENERATING)).thenReturn(true);

        assertTrue(queue.claimNext("worker-b").isEmpty());

        verify(repository, never()).findNextPendingForUpdate();
    }

    @Test
    void fullOwnerCannotReserveAnotherSlot() {
        when(repository.countOutstanding(7L)).thenReturn(3L);
        assertThrows(BundleQueueFullException.class, () -> queue.reserveSlot(7L));
    }

    @Test
    void restoringAnArchivedBundleUsesTheSameCapacityLimit() {
        when(repository.restoreArchived(42L, 7L)).thenReturn(1);
        when(repository.countOutstanding(7L)).thenReturn(4L);
        assertThrows(BundleQueueFullException.class, () -> queue.restoreArchived(42L, 7L));
    }

    @Test
    void duplicateRestoreDoesNotConsumeAnotherSlot() {
        queue.restoreArchived(42L, 7L);
        verify(repository, never()).countOutstanding(7L);
    }

    @Test
    void staleWorkerCannotHeartbeatAReassignedBundle() {

        assertThrows(IllegalStateException.class,
                () -> queue.heartbeat(42L, "stale-worker"));
    }

    private DownloadBundle bundle(long id, DownloadBundleStatus status) {

        DownloadBundle bundle = new DownloadBundle();
        bundle.setId(id);
        bundle.setUserId(7L);
        bundle.setStatus(status);
        return bundle;
    }
}
