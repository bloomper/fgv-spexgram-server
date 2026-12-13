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

import lombok.extern.slf4j.Slf4j;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import nu.fgv.spexgram.server.audit.AuditService;
import nu.fgv.spexgram.server.util.StoredText;
import nu.fgv.spexgram.server.immich.ImmichClient;
import nu.fgv.spexgram.server.immich.ImmichUnavailableException;
import nu.fgv.spexgram.server.settings.SettingsService;
import nu.fgv.spexgram.server.visibility.Visibility;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

/**
 * Follows what Immich does with the files (section 8 of the spec): items are {@code PROCESSING} until Immich has made
 * their thumbnails and, for videos, transcoded them when they need it; then their size, date taken and position are
 * copied. Videos longer than the setting allows are rejected and their files deleted. Also finds assets Immich has that
 * Spexgram does not know, e.g. from a bulk import, and lists them as unsorted (5.6), and notices items whose file is
 * gone from Immich.
 *
 * @author Anders Jacobsson
 * @since 1.0
 */
@Slf4j
@Component
public class ItemProcessing {

    static final Duration GIVE_UP = Duration.ofHours(6);
    /**
     * How long an asset Immich just got is left alone by the scans: its upload may not have made its item yet.
     */
    static final Duration SETTLE = Duration.ofMinutes(10);
    /**
     * How long a photo's edits may wait for Immich's {@code editor} queue before it gets new addresses anyway.
     */
    static final Duration EDIT_GIVE_UP = Duration.ofHours(1);
    static final String EDITOR_QUEUE = "editor";
    static final String VIDEO_QUEUE = "videoConversion";
    /**
     * How many items in a row Immich may fail to answer for before the poll stops until its next run.
     */
    static final int MAX_FAILURES_IN_A_ROW = 3;

    private final ItemRepository repository;
    private final ImmichClient immichClient;
    private final SettingsService settingsService;
    private final AuditService auditService;
    private final TransactionTemplate transactionTemplate;
    private final Clock clock;

    public ItemProcessing(final ItemRepository repository, final ImmichClient immichClient,
                          final SettingsService settingsService, final AuditService auditService,
                          final TransactionTemplate transactionTemplate, final Clock clock) {
        this.repository = repository;
        this.immichClient = immichClient;
        this.settingsService = settingsService;
        this.auditService = auditService;
        this.transactionTemplate = transactionTemplate;
        this.clock = clock;
    }

    /**
     * Copies what Immich knows of an asset onto its item; the date taken only while the item is processing, since
     * editors may change it afterwards.
     */
    static void copy(final ImmichClient.Asset asset, final Item item) {
        item.setType(asset.video() ? ItemType.VIDEO : ItemType.PHOTO);
        item.setWidth(asset.width());
        item.setHeight(asset.height());
        item.setDurationMs(asset.durationMs());
        item.setThumbhash(asset.thumbhash());
        if (asset.fileSize() != null) {
            item.setFileSize(asset.fileSize());
        }
        if (item.getStatus() == ItemStatus.PROCESSING) {
            item.setTakenAt(asset.takenAt());
            item.setLatitude(asset.latitude());
            item.setLongitude(asset.longitude());
        }
    }

    /**
     * Checks every item Immich is processing, and photos whose edited thumbnails it is making.
     */
    @SchedulerLock(name = "processing-poll", lockAtMostFor = "PT10M")
    public void poll() {
        // Edits first: they are few, and must not wait behind every video Immich is transcoding
        try {
            followEdits();
        } catch (final ImmichUnavailableException e) {
            log.warn("Could not follow photos' edits in Immich: {}", e.getMostSpecificCause().getMessage());
        }

        final BooleanSupplier transcoding = transcoding();
        int failedInARow = 0;

        for (final Item item : repository.findByStatus(ItemStatus.PROCESSING)) {
            try {
                refreshOne(item.getId(), transcoding);
                failedInARow = 0;
            } catch (final ImmichUnavailableException e) {
                // One slow answer from a busy Immich does not stop the others; several in a row, and Immich is down
                if (++failedInARow >= MAX_FAILURES_IN_A_ROW) {
                    throw e;
                }
                log.debug("Could not check item {} in Immich", item.getId(), e);
            }
        }
    }

    /**
     * Whether Immich's {@code videoConversion} queue has work, asked once and only when needed: a video waits there
     * for as long as it takes, behind every video uploaded before it.
     */
    private BooleanSupplier transcoding() {
        final AtomicReference<Boolean> busy = new AtomicReference<>();

        return () -> {
            if (busy.get() == null) {
                busy.set(immichClient.queues().stream()
                        .anyMatch(queue -> VIDEO_QUEUE.equals(queue.name()) && queue.active() + queue.waiting() > 0));
            }
            return busy.get();
        };
    }

    /**
     * Gives edited photos new media addresses once Immich's {@code editor} queue is empty, so that their edited
     * thumbnails and previews are made: the media server caches by address, and a new address before then would keep
     * the old picture. Their size and thumbhash change with the edits. Only photos edited before the queue was read are
     * finished: one edited since may not be in it yet. After {@link #EDIT_GIVE_UP} they are finished anyway.
     */
    void followEdits() {
        final List<Item> pending = repository.findByEditPendingSinceIsNotNull();

        if (pending.isEmpty()) {
            return;
        }

        final Instant checked = clock.instant();
        final boolean done = immichClient.queues().stream()
                .filter(queue -> EDITOR_QUEUE.equals(queue.name()))
                .allMatch(queue -> queue.active() == 0 && queue.waiting() == 0);
        final Instant givenUp = checked.minus(EDIT_GIVE_UP);

        for (final Item item : pending) {
            final Instant since = item.getEditPendingSince();

            if (since == null || since.isAfter(checked) || !done && since.isAfter(givenUp)) {
                continue;
            }

            final Optional<ImmichClient.Asset> asset = item.getImmichAssetId() == null ? Optional.empty() : immichClient.asset(item.getImmichAssetId());

            try {
                transactionTemplate.executeWithoutResult(_ -> {
                    final Item current = repository.findById(item.getId()).orElse(null);

                    if (current == null || current.getEditPendingSince() == null || current.getEditPendingSince().isAfter(checked)) {
                        return;
                    }
                    asset.ifPresent(found -> {
                        current.setWidth(found.width());
                        current.setHeight(found.height());
                        if (found.thumbhash() != null) {
                            current.setThumbhash(found.thumbhash());
                        }
                    });
                    current.setEditRevision(current.getEditRevision() + 1);
                    current.setEditPendingSince(null);
                });
            } catch (final OptimisticLockingFailureException e) {
                log.debug("Item {} changed while its edits were checked", item.getId());
            }
        }
    }

    /**
     * Checks one item now, e.g. right after its upload.
     */
    public void refresh(final Long itemId) {
        try {
            refreshOne(itemId, transcoding());
        } catch (final ImmichUnavailableException e) {
            log.debug("Could not check item {} in Immich", itemId, e);
        }
    }

    private void refreshOne(final Long itemId, final BooleanSupplier transcoding) {
        final Item snapshot = repository.findById(itemId).filter(item -> item.getStatus() == ItemStatus.PROCESSING).orElse(null);

        if (snapshot == null || snapshot.getImmichAssetId() == null) {
            return;
        }

        final UUID assetId = snapshot.getImmichAssetId();
        final Optional<ImmichClient.Asset> asset = immichClient.asset(assetId);
        // A video is ready only once transcoded: Immich transcodes every one, and the browser version carries none of
        // the original's metadata (location, creation time), which viewers who may not download originals must not get
        final boolean transcoded = asset.filter(found -> found.video() && found.hasThumbnail())
                .map(_ -> immichClient.isEncoded(assetId))
                .orElse(false);
        final boolean ready = asset.filter(ImmichClient.Asset::hasThumbnail)
                .map(found -> !found.video() || transcoded)
                .orElse(false);
        final long maxVideoMs = Duration.ofMinutes(settingsService.current().getMaxVideoMinutes()).toMillis();

        try {
            transactionTemplate.executeWithoutResult(_ -> {
                final Item item = repository.findById(itemId).orElse(null);

                if (item == null || item.getStatus() != ItemStatus.PROCESSING || !assetId.equals(item.getImmichAssetId())) {
                    return;
                }
                if (asset.isEmpty()) {
                    fail(item, ItemFailure.MISSING);
                    return;
                }
                copy(asset.get(), item);
                item.setTranscoded(transcoded);
                if (asset.get().video() && item.getDurationMs() != null && item.getDurationMs() > maxVideoMs) {
                    immichClient.delete(List.of(assetId));
                    item.setImmichAssetId(null);
                    fail(item, ItemFailure.TOO_LONG);
                } else if (ready) {
                    item.setStatus(ItemStatus.READY);
                    item.setProcessingSince(null);
                } else if (item.getProcessingSince() != null && item.getProcessingSince().plus(GIVE_UP).isBefore(clock.instant())
                        && !(asset.get().video() && asset.get().hasThumbnail() && transcoding.getAsBoolean())) {
                    // A video Immich has made the thumbnail of is only waiting to be transcoded, while the queue moves
                    fail(item, ItemFailure.NOT_PROCESSED);
                }
            });
        } catch (final OptimisticLockingFailureException e) {
            // An editor changed the item meanwhile; the next poll looks again
            log.debug("Item {} changed while it was checked", itemId);
        }
    }

    /**
     * Whether the item has not changed since the listing of Immich's assets started, so its asset should be in it.
     */
    private static boolean changedBefore(final Item item, final Instant started) {
        final Instant changed = item.getLastModifiedAt() != null ? item.getLastModifiedAt() : item.getCreatedAt();

        return changed != null && changed.isBefore(started);
    }

    private void fail(final Item item, final ItemFailure failure) {
        item.setStatus(ItemStatus.FAILED);
        item.setFailure(failure);
        item.setProcessingSince(null);
        log.info("Item {} failed: {}", item.getUuid(), failure);
    }

    /**
     * Lists every asset in Immich that no item refers to as an unsorted item, e.g. after a bulk import with the command
     * line tool.
     */
    @SchedulerLock(name = "unsorted-scan", lockAtMostFor = "PT30M")
    public void scanUnsorted() {
        final Set<UUID> known = new HashSet<>(repository.findAllAssetIds());
        final AtomicInteger found = new AtomicInteger();
        final Instant settled = clock.instant().minus(SETTLE);

        immichClient.forEachAsset(asset -> {
            if (known.contains(asset.id()) || asset.createdAt() == null || asset.createdAt().isAfter(settled)) {
                return;
            }
            transactionTemplate.executeWithoutResult(_ -> {
                final Item item = new Item();

                item.setImmichAssetId(asset.id());
                item.setOriginalFileName(asset.originalFileName());
                item.setVisibility(Visibility.UNPUBLISHED);
                item.setStatus(ItemStatus.PROCESSING);
                item.setProcessingSince(clock.instant());
                copy(asset, item);
                // A video waits for its browser version, which the processing poll follows
                if (asset.hasThumbnail() && !asset.video()) {
                    item.setStatus(ItemStatus.READY);
                    item.setProcessingSince(null);
                }
                repository.save(item);
            });
            found.incrementAndGet();
        });
        if (found.get() > 0) {
            auditService.record("CREATE", "ITEM", null, StoredText.of("audit.item.foundInImmich", found.get()));
            log.info("Found {} unsorted items in Immich", found.get());
        }
    }

    /**
     * Marks items whose file Immich no longer has as failed, and follows again items given up on whose thumbnail Immich
     * has made since, e.g. videos that waited long to be transcoded.
     */
    @SchedulerLock(name = "item-check", lockAtMostFor = "PT30M")
    public void checkExistence() {
        final Set<UUID> inImmich = new HashSet<>();
        final Set<UUID> withThumbnail = new HashSet<>();
        final Instant started = clock.instant();

        immichClient.forEachAsset(asset -> {
            inImmich.add(asset.id());
            if (asset.hasThumbnail()) {
                withThumbnail.add(asset.id());
            }
        });
        transactionTemplate.executeWithoutResult(_ -> {
            int missing = 0;
            int found = 0;

            for (final Item item : repository.findAll()) {
                if (item.getImmichAssetId() == null || !changedBefore(item, started)) {
                    continue;
                }
                if (!inImmich.contains(item.getImmichAssetId())) {
                    if (item.getFailure() != ItemFailure.MISSING) {
                        fail(item, ItemFailure.MISSING);
                        missing++;
                    }
                } else if (item.getFailure() == ItemFailure.NOT_PROCESSED && withThumbnail.contains(item.getImmichAssetId())) {
                    // Immich got on with it after the poll gave up: the poll looks at it again
                    item.setStatus(ItemStatus.PROCESSING);
                    item.setFailure(null);
                    item.setProcessingSince(clock.instant());
                    found++;
                } else if (item.getFailure() == ItemFailure.MISSING) {
                    // Immich has it after all (it was wrongly listed as missing): the poll looks at it again
                    item.setStatus(ItemStatus.PROCESSING);
                    item.setFailure(null);
                    item.setProcessingSince(clock.instant());
                    found++;
                }
            }
            if (found > 0) {
                log.warn("{} items marked missing or not processed are in Immich after all; they are followed again", found);
            }
            if (missing > 0) {
                log.warn("{} items' files are missing in Immich", missing);
            }
        });
    }
}
