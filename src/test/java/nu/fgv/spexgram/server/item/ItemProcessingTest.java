/*
 * Copyright 2026 the original author or authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package nu.fgv.spexgram.server.item;

import nu.fgv.spexgram.server.audit.AuditService;
import nu.fgv.spexgram.server.immich.ImmichClient;
import nu.fgv.spexgram.server.immich.ImmichUnavailableException;
import nu.fgv.spexgram.server.settings.Settings;
import nu.fgv.spexgram.server.settings.SettingsService;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.IOException;
import java.time.Clock;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.function.Consumer;

import java.time.Instant;
import java.time.LocalDateTime;

import static nu.fgv.spexgram.server.util.TestUuids.uuid;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * What an item copies of its asset in Immich.
 *
 * @author Anders Jacobsson
 * @since 1.0
 */
class ItemProcessingTest {

    private static ImmichClient.Asset asset(final String thumbhash, final LocalDateTime takenAt) {
        return new ImmichClient.Asset(uuid(1), false, Instant.parse("2026-11-01T10:00:00Z"), thumbhash, takenAt,
                640, 480, null, 1234L, 57.689, 11.974, "IMG_1.jpg");
    }

    @Test
    void anItemTakesItsThumbhashAlwaysButItsDateOnlyWhileProcessing() {
        final Item item = new Item();
        final LocalDateTime taken = LocalDateTime.of(2024, 2, 14, 20, 0);

        ItemProcessing.copy(asset("1QcSHQRnh493V4dIh4eXh1h4kJUI", taken), item);
        assertThat(item.getThumbhash()).isEqualTo("1QcSHQRnh493V4dIh4eXh1h4kJUI");
        assertThat(item.getTakenAt()).isEqualTo(taken);
        assertThat(item.getWidth()).isEqualTo(640);

        item.setStatus(ItemStatus.READY);
        ItemProcessing.copy(asset("3OcRJYB4d3h/iIeHeEh3eIhw+j2w", taken.plusYears(1)), item);
        assertThat(item.getThumbhash()).isEqualTo("3OcRJYB4d3h/iIeHeEh3eIhw+j2w");
        assertThat(item.getTakenAt()).isEqualTo(taken);
    }

    private static Item item(final int id, final ItemStatus status, final ItemFailure failure) {
        final Item item = new Item();

        item.setImmichAssetId(uuid(id));
        item.setStatus(status);
        item.setFailure(failure);
        item.setCreatedAt(Instant.parse("2026-12-07T10:00:00Z"));
        return item;
    }

    @Test
    void theExistenceCheckMarksWhatImmichLacksAndRevivesWhatItWronglyMarked() {
        final ItemRepository repository = mock(ItemRepository.class);
        final ImmichClient immich = mock(ImmichClient.class);
        final Item present = item(1, ItemStatus.READY, null);
        final Item gone = item(2, ItemStatus.READY, null);
        final Item wronglyMissing = item(3, ItemStatus.FAILED, ItemFailure.MISSING);
        final Item stillMissing = item(4, ItemStatus.FAILED, ItemFailure.MISSING);

        when(repository.findAll()).thenReturn(List.of(present, gone, wronglyMissing, stillMissing));
        doAnswer(call -> {
            final Consumer<ImmichClient.Asset> each = call.getArgument(0);

            each.accept(new ImmichClient.Asset(uuid(1), false, null, null, null, 0, 0, null, 0L, null, null, "a.jpg"));
            each.accept(new ImmichClient.Asset(uuid(3), false, null, null, null, 0, 0, null, 0L, null, null, "c.jpg"));
            return null;
        }).when(immich).forEachAsset(any());

        new ItemProcessing(repository, immich, mock(SettingsService.class), mock(AuditService.class),
                new TransactionTemplate(mock(PlatformTransactionManager.class)), Clock.fixed(Instant.parse("2026-12-08T10:00:00Z"), ZoneOffset.UTC))
                .checkExistence();

        assertThat(present.getStatus()).isEqualTo(ItemStatus.READY);
        assertThat(gone.getStatus()).isEqualTo(ItemStatus.FAILED);
        assertThat(gone.getFailure()).isEqualTo(ItemFailure.MISSING);
        assertThat(wronglyMissing.getStatus()).isEqualTo(ItemStatus.PROCESSING);
        assertThat(wronglyMissing.getFailure()).isNull();
        assertThat(stillMissing.getStatus()).isEqualTo(ItemStatus.FAILED);
    }

    private static Item pending(final long id, final String since) {
        final Item item = item((int) id, ItemStatus.READY, null);

        item.setId(id);
        item.setEditPendingSince(Instant.parse(since));
        return item;
    }

    private static ItemProcessing processing(final ItemRepository repository, final ImmichClient immich) {
        return new ItemProcessing(repository, immich, mock(SettingsService.class), mock(AuditService.class),
                new TransactionTemplate(mock(PlatformTransactionManager.class)), Clock.fixed(Instant.parse("2026-12-08T10:00:00Z"), ZoneOffset.UTC));
    }

    @Test
    void anEditedPhotoGetsNewAddressesItsSizeAndThumbhashOnceImmichsEditorQueueIsEmpty() {
        final ItemRepository repository = mock(ItemRepository.class);
        final ImmichClient immich = mock(ImmichClient.class);
        final Item edited = pending(1, "2026-12-08T09:59:00Z");

        when(repository.findByEditPendingSinceIsNotNull()).thenReturn(List.of(edited));
        when(repository.findById(1L)).thenReturn(Optional.of(edited));
        when(immich.asset(uuid(1))).thenReturn(Optional.of(asset("3OcRJYB4d3h/iIeHeEh3eIhw+j2w", null)));
        when(immich.queues()).thenReturn(List.of(new ImmichClient.Queue("editor", false, 1, 0, 0)));

        processing(repository, immich).followEdits();
        assertThat(edited.getEditRevision()).isZero();
        assertThat(edited.getEditPendingSince()).isNotNull();

        when(immich.queues()).thenReturn(List.of(new ImmichClient.Queue("editor", false, 0, 0, 0),
                new ImmichClient.Queue("thumbnailGeneration", false, 3, 10, 0)));
        processing(repository, immich).followEdits();
        assertThat(edited.getEditRevision()).isEqualTo(1);
        assertThat(edited.getEditPendingSince()).isNull();
        assertThat(edited.getWidth()).isEqualTo(640);
        assertThat(edited.getThumbhash()).isEqualTo("3OcRJYB4d3h/iIeHeEh3eIhw+j2w");
    }

    @Test
    void anEditedPhotoGetsNewAddressesAfterAnHourEvenIfTheQueueIsBusy() {
        final ItemRepository repository = mock(ItemRepository.class);
        final ImmichClient immich = mock(ImmichClient.class);
        final Item old = pending(1, "2026-12-08T08:30:00Z");
        final Item recent = pending(2, "2026-12-08T09:30:00Z");

        when(repository.findByEditPendingSinceIsNotNull()).thenReturn(List.of(old, recent));
        when(repository.findById(1L)).thenReturn(Optional.of(old));
        when(repository.findById(2L)).thenReturn(Optional.of(recent));
        when(immich.queues()).thenReturn(List.of(new ImmichClient.Queue("editor", false, 0, 5, 0)));

        processing(repository, immich).followEdits();
        assertThat(old.getEditRevision()).isEqualTo(1);
        assertThat(recent.getEditRevision()).isZero();
    }

    private static ImmichClient.Asset video(final int id, final String thumbhash) {
        return new ImmichClient.Asset(uuid(id), true, Instant.parse("2026-12-07T10:00:00Z"), thumbhash, null,
                1920, 1080, 60_000L, 1234L, null, null, "film.mp4");
    }

    private static Item processingVideo(final long id, final String since) {
        final Item item = item((int) id, ItemStatus.PROCESSING, null);

        item.setId(id);
        item.setType(ItemType.VIDEO);
        item.setProcessingSince(Instant.parse(since));
        return item;
    }

    private static ItemProcessing videoProcessing(final ItemRepository repository, final ImmichClient immich) {
        final SettingsService settings = mock(SettingsService.class);

        when(settings.current()).thenReturn(new Settings());
        return new ItemProcessing(repository, immich, settings, mock(AuditService.class),
                new TransactionTemplate(mock(PlatformTransactionManager.class)), Clock.fixed(Instant.parse("2026-12-08T10:00:00Z"), ZoneOffset.UTC));
    }

    @Test
    void aVideoWaitingToBeTranscodedIsNotGivenUpOnWhileImmichsQueueMoves() {
        final ItemRepository repository = mock(ItemRepository.class);
        final ImmichClient immich = mock(ImmichClient.class);
        final Item waiting = processingVideo(1, "2026-12-07T10:00:00Z");
        final Item neverProcessed = processingVideo(2, "2026-12-07T10:00:00Z");

        when(repository.findByStatus(ItemStatus.PROCESSING)).thenReturn(List.of(waiting, neverProcessed));
        when(repository.findById(1L)).thenReturn(Optional.of(waiting));
        when(repository.findById(2L)).thenReturn(Optional.of(neverProcessed));
        when(immich.asset(uuid(1))).thenReturn(Optional.of(video(1, "1QcSHQRnh493V4dIh4eXh1h4kJUI")));
        when(immich.asset(uuid(2))).thenReturn(Optional.of(video(2, null)));
        when(immich.queues()).thenReturn(List.of(new ImmichClient.Queue("videoConversion", false, 1, 73, 0)));

        videoProcessing(repository, immich).poll();
        // Its thumbnail is made: it waits its turn in the queue
        assertThat(waiting.getStatus()).isEqualTo(ItemStatus.PROCESSING);
        assertThat(waiting.getThumbhash()).isEqualTo("1QcSHQRnh493V4dIh4eXh1h4kJUI");
        // Immich never made anything of this one
        assertThat(neverProcessed.getStatus()).isEqualTo(ItemStatus.FAILED);

        // Once the queue is empty and the video still is not transcoded, it is given up on
        when(immich.queues()).thenReturn(List.of(new ImmichClient.Queue("videoConversion", false, 0, 0, 1)));
        videoProcessing(repository, immich).poll();
        assertThat(waiting.getStatus()).isEqualTo(ItemStatus.FAILED);
        assertThat(waiting.getFailure()).isEqualTo(ItemFailure.NOT_PROCESSED);
    }

    @Test
    void theExistenceCheckFollowsAgainItemsGivenUpOnWhoseThumbnailImmichHasMadeSince() {
        final ItemRepository repository = mock(ItemRepository.class);
        final ImmichClient immich = mock(ImmichClient.class);
        final Item caughtUp = item(1, ItemStatus.FAILED, ItemFailure.NOT_PROCESSED);
        final Item stillNothing = item(2, ItemStatus.FAILED, ItemFailure.NOT_PROCESSED);

        when(repository.findAll()).thenReturn(List.of(caughtUp, stillNothing));
        doAnswer(call -> {
            final Consumer<ImmichClient.Asset> each = call.getArgument(0);

            each.accept(video(1, "1QcSHQRnh493V4dIh4eXh1h4kJUI"));
            each.accept(video(2, null));
            return null;
        }).when(immich).forEachAsset(any());

        processing(repository, immich).checkExistence();

        assertThat(caughtUp.getStatus()).isEqualTo(ItemStatus.PROCESSING);
        assertThat(caughtUp.getFailure()).isNull();
        assertThat(stillNothing.getStatus()).isEqualTo(ItemStatus.FAILED);
    }

    @Test
    void aBusyImmichFailingToAnswerForOneItemStopsNeitherTheOthersNorTheEdits() {
        final ItemRepository repository = mock(ItemRepository.class);
        final ImmichClient immich = mock(ImmichClient.class);
        final Item slow = processingVideo(1, "2026-12-08T09:00:00Z");
        final Item done = processingVideo(2, "2026-12-08T09:00:00Z");
        final Item edited = pending(3, "2026-12-08T09:59:00Z");

        when(repository.findByStatus(ItemStatus.PROCESSING)).thenReturn(List.of(slow, done));
        when(repository.findById(2L)).thenReturn(Optional.of(done));
        when(repository.findById(3L)).thenReturn(Optional.of(edited));
        when(repository.findByEditPendingSinceIsNotNull()).thenReturn(List.of(edited));
        when(immich.asset(uuid(1))).thenThrow(new ImmichUnavailableException(new IOException("Read timed out")));
        when(immich.asset(uuid(2))).thenReturn(Optional.of(video(2, "1QcSHQRnh493V4dIh4eXh1h4kJUI")));
        when(immich.isEncoded(uuid(2))).thenReturn(true);
        when(immich.queues()).thenReturn(List.of(new ImmichClient.Queue("editor", false, 0, 0, 0)));

        videoProcessing(repository, immich).poll();

        assertThat(done.getStatus()).isEqualTo(ItemStatus.READY);
        assertThat(slow.getStatus()).isEqualTo(ItemStatus.PROCESSING);
        assertThat(edited.getEditRevision()).isEqualTo(1);
    }
}
