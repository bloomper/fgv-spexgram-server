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
import nu.fgv.spexgram.server.settings.SettingsService;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.ZoneOffset;
import java.util.List;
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
}
