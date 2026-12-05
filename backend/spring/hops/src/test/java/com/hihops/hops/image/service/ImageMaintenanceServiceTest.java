package com.hihops.hops.image.service;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import java.util.UUID;

import org.junit.jupiter.api.Test;

import com.hihops.hops.image.dto.ImageVersionCursor;
import com.hihops.hops.image.repository.ImageLifecycleRepository;

class ImageMaintenanceServiceTest {
    @Test
    void 완료한_첨부만_기록하고_실패한_첨부는_재시도_대상으로_남긴다() {
        var expiry = mock(ImageExpiryService.class);
        var sweep = mock(ImageSweepService.class);
        var attachments = mock(ImageLifecycleRepository.class);
        var complete = new ImageSweepService.Cursor(UUID.randomUUID(), null, null);
        var failed = new ImageSweepService.Cursor(UUID.randomUUID(), null, null);
        when(sweep.sweepNext(null)).thenReturn(new ImageSweepService.Step(complete, false, false));
        when(sweep.sweepNext(complete)).thenReturn(new ImageSweepService.Step(failed, false, true));
        when(sweep.sweepNext(failed)).thenReturn(new ImageSweepService.Step(null, true, false));
        new ImageMaintenanceService(expiry, sweep, attachments).runBatch();
        verify(expiry).expireBatch();
        verify(attachments).markCleaned(complete.after());
        verifyNoMoreInteractions(attachments);
    }

    @Test
    void 한_번의_정리_예산을_소진하면_다음_실행에_페이지를_이어간다() {
        var expiry = mock(ImageExpiryService.class);
        var sweep = mock(ImageSweepService.class);
        var attachments = mock(ImageLifecycleRepository.class);
        var cursor = new ImageSweepService.Cursor(null, UUID.randomUUID(), new ImageVersionCursor("key", "version"));
        when(sweep.sweepNext(any())).thenReturn(new ImageSweepService.Step(cursor, false, false));
        var job = new ImageMaintenanceService(expiry, sweep, attachments);
        job.runBatch();
        verify(sweep, times(ImageMaintenanceService.MAX_STEPS)).sweepNext(any());
        verifyNoInteractions(attachments);
        clearInvocations(sweep);
        job.runBatch();
        verify(sweep, times(ImageMaintenanceService.MAX_STEPS)).sweepNext(cursor);
    }
}
