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

import jakarta.persistence.criteria.Expression;
import nu.fgv.spexgram.server.album.Album;
import nu.fgv.spexgram.server.album.AlbumDtos.VisibilityCount;
import nu.fgv.spexgram.server.album.AlbumRepository;
import nu.fgv.spexgram.server.album.AlbumService;
import nu.fgv.spexgram.server.album.WiderAudience;
import nu.fgv.spexgram.server.audit.AuditService;
import nu.fgv.spexgram.server.util.StoredText;
import nu.fgv.spexgram.server.immich.ImmichClient;
import nu.fgv.spexgram.server.item.ItemDtos.ImmichJob;
import nu.fgv.spexgram.server.item.ItemDtos.ItemDto;
import nu.fgv.spexgram.server.item.ItemDtos.ItemInput;
import nu.fgv.spexgram.server.item.ItemDtos.ItemPage;
import nu.fgv.spexgram.server.item.ItemDtos.ItemsInput;
import nu.fgv.spexgram.server.item.ItemDtos.ItemsUpdateResult;
import nu.fgv.spexgram.server.item.ItemDtos.UnsortedDay;
import nu.fgv.spexgram.server.item.ItemDtos.UploadResult;
import nu.fgv.spexgram.server.util.error.BadRequestException;
import nu.fgv.spexgram.server.util.error.ResourceNotFoundException;
import nu.fgv.spexgram.server.visibility.Viewer;
import nu.fgv.spexgram.server.visibility.ViewerService;
import nu.fgv.spexgram.server.visibility.Visibility;
import org.jspecify.annotations.Nullable;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * Items: what the viewer may see of them, and editing, moving, publishing and trashing them for editors.
 *
 * @author Anders Jacobsson
 * @since 1.0
 */
@Service
public class ItemService {

    /**
     * The largest page of an album's items, for visitors and members, who may ask for one per album of a page.
     */
    static final int MAX_PAGE = 100;
    /**
     * The largest page for editors, whose album page lists every item at once.
     */
    static final int MAX_EDITOR_PAGE = 500;
    static final int MAX_IDS = 200;
    static final int MAX_BULK = 1000;
    private static final int MAX_TEXT = 255;
    private static final Sort BY_TAKEN = Sort.by(Sort.Order.asc("takenAt").nullsLast(), Sort.Order.asc("id"));

    private final ItemRepository repository;
    private final AlbumRepository albumRepository;
    private final AlbumService albumService;
    private final ViewerService viewerService;
    private final ItemViews views;
    private final AuditService auditService;
    private final ImmichClient immichClient;
    private final ItemIntake intake;
    private final Clock clock;

    @SuppressWarnings("java:S107")
    public ItemService(final ItemRepository repository, final AlbumRepository albumRepository,
                       final AlbumService albumService, final ViewerService viewerService, final ItemViews views, final AuditService auditService,
                       final ImmichClient immichClient, final ItemIntake intake, final Clock clock) {
        this.repository = repository;
        this.albumRepository = albumRepository;
        this.albumService = albumService;
        this.viewerService = viewerService;
        this.views = views;
        this.auditService = auditService;
        this.immichClient = immichClient;
        this.intake = intake;
        this.clock = clock;
    }

    private static Specification<Item> inAlbum(final Album album) {
        return (root, query, builder) -> builder.equal(root.get("album"), album);
    }

    static String describe(final Item item) {
        return StringUtils.hasText(item.getCaption()) ? "\"" + item.getCaption() + "\""
                : Objects.requireNonNullElse(item.getOriginalFileName(), item.getUuid().toString());
    }

    private static @Nullable String text(final @Nullable String value) {
        if (!StringUtils.hasText(value)) {
            return null;
        }
        if (value.strip().length() > MAX_TEXT) {
            throw new BadRequestException("error.item.tooLong", MAX_TEXT);
        }
        return value.strip();
    }

    private static @Nullable LocalDateTime taken(final @Nullable String value) {
        if (!StringUtils.hasText(value)) {
            return null;
        }
        try {
            return LocalDateTime.parse(value.strip());
        } catch (final DateTimeParseException e) {
            throw new BadRequestException("error.item.taken");
        }
    }

    private static @Nullable LocalDate takenDay(final @Nullable String value) {
        if (!StringUtils.hasText(value)) {
            return null;
        }
        try {
            return LocalDate.parse(value.strip());
        } catch (final DateTimeParseException e) {
            throw new BadRequestException("error.item.takenDate");
        }
    }

    private List<ItemDto> toDtos(final Collection<Item> items, final Viewer viewer) {
        final ItemViews.Context context = views.context(viewer);

        return items.stream().map(item -> views.toDto(item, context)).toList();
    }

    // ---------------------------------------------------------------------------------------------- reading

    @Transactional(readOnly = true)
    public @Nullable ItemDto item(final UUID id) {
        final Viewer viewer = viewerService.current();

        return repository.findByUuid(id).filter(item -> ItemViews.canSee(item, viewer)).map(item -> views.toDto(item, viewer)).orElse(null);
    }

    /**
     * The public items among the ids, as visitors see them, in the given order, for Spexipedia and other applications;
     * Spexipedia's service account also gets members' items.
     */
    @Transactional(readOnly = true)
    public List<ItemDto> publicItems(final List<UUID> ids) {
        final Viewer current = viewerService.currentForSpexipedia();

        return itemsByIds(ids, current.kind() == Viewer.Kind.SPEXIPEDIA ? current : Viewer.visitor());
    }

    /**
     * The items among the ids the viewer may see, in the given order, with fresh signed addresses: for a page that has
     * been open longer than its addresses last.
     */
    @Transactional(readOnly = true)
    public List<ItemDto> itemMedia(final List<UUID> ids) {
        return itemsByIds(ids, viewerService.current());
    }

    private List<ItemDto> itemsByIds(final List<UUID> ids, final Viewer viewer) {
        if (ids.size() > MAX_IDS) {
            throw new BadRequestException("error.item.tooMany", MAX_IDS);
        }

        final Map<UUID, Item> byId = repository.findByUuidIn(ids).stream().collect(Collectors.toMap(Item::getUuid, Function.identity()));

        return toDtos(ids.stream().distinct().map(byId::get).filter(Objects::nonNull)
                .filter(item -> ItemViews.canSee(item, viewer)).toList(), viewer);
    }

    /**
     * A page of an album's items the viewer may see, by when they were taken. Like the album's item count and cover, it
     * resolves as Spexipedia's service account for it, which also sees members' items, as spexAlbums does.
     */
    @Transactional(readOnly = true)
    public ItemPage albumItems(final UUID albumId, final int page, final int size) {
        final Viewer viewer = viewerService.currentForSpexipedia();
        final Album album = albumRepository.findByUuid(albumId).filter(found -> ItemViews.canSee(found, viewer))
                .orElseThrow(() -> new ResourceNotFoundException(Album.class, albumId));
        final int p = Math.max(page, 0);
        final int s = Math.clamp(size, 1, viewer.isEditor() ? MAX_EDITOR_PAGE : MAX_PAGE);
        // Editors open trashed albums to restore them, so their items are listed there too
        final Specification<Item> visible = viewer.isEditor() && album.isTrashed()
                ? (root, query, builder) -> builder.isNull(root.get("trashedAt"))
                : ItemSpecifications.visibleTo(viewer);
        final Page<Item> items = repository.findAll(visible.and(inAlbum(album)), PageRequest.of(p, s, BY_TAKEN));

        return new ItemPage(toDtos(items.getContent(), viewer), items.getTotalElements(), p, s);
    }

    /**
     * How many items of each album the viewer may see.
     */
    @Transactional(readOnly = true)
    public Map<UUID, Integer> itemCounts(final Collection<UUID> albumIds) {
        return itemCounts(albumIds, viewerService.currentForSpexipedia());
    }

    /**
     * How many items of each album the given viewer may see, e.g. {@link Viewer#visitor()} for MCP.
     */
    @Transactional(readOnly = true)
    public Map<UUID, Integer> itemCounts(final Collection<UUID> albumIds, final Viewer viewer) {
        final List<Album> albums = albumIds.isEmpty() ? List.of() : albumRepository.findByUuidIn(albumIds);
        // One query for the whole page of albums, which visitors can ask for 50 at a time (editors 500)
        final Map<Long, Long> byId = repository.countByAlbum(ItemSpecifications.visibleTo(viewer), albums);
        final Map<UUID, Integer> counts = new HashMap<>();

        albums.forEach(album -> counts.put(album.getUuid(), byId.getOrDefault(album.getId(), 0L).intValue()));
        return counts;
    }

    /**
     * The covers of albums: the chosen one if the viewer may see it, else the first item they may see. A fixed number
     * of queries for any number of albums; albums without a cover are left out.
     */
    @Transactional(readOnly = true)
    public Map<UUID, ItemDto> covers(final Collection<UUID> albumIds) {
        final Viewer viewer = viewerService.currentForSpexipedia();
        final List<Album> albums = albumIds.isEmpty() ? List.of() : albumRepository.findByUuidIn(albumIds);
        final Map<Long, Item> covers = new HashMap<>();
        final Set<Long> chosenIds = albums.stream().map(Album::getCoverItemId).filter(Objects::nonNull).collect(Collectors.toSet());

        if (!chosenIds.isEmpty()) {
            final Map<Long, Album> byCover = new HashMap<>();

            albums.stream().filter(album -> album.getCoverItemId() != null).forEach(album -> byCover.put(album.getCoverItemId(), album));
            repository.findAllById(chosenIds).stream()
                    .filter(item -> {
                        final Album album = byCover.get(item.getId());

                        return album != null && item.getAlbum() != null && item.getAlbum().getId().equals(album.getId());
                    })
                    .filter(item -> ItemViews.canSee(item, viewer) && !item.isTrashed() && item.getStatus() == ItemStatus.READY)
                    .forEach(item -> covers.put(item.getAlbum().getId(), item));
        }

        final List<Album> withoutChosen = albums.stream().filter(album -> !covers.containsKey(album.getId())).toList();
        final Map<Long, Long> firstIds = repository.firstByAlbum(ItemSpecifications.visibleTo(viewer), withoutChosen);

        if (!firstIds.isEmpty()) {
            repository.findAllById(List.copyOf(firstIds.values())).forEach(item -> covers.put(item.getAlbum().getId(), item));
        }

        final ItemViews.Context context = views.context(viewer);
        final Map<UUID, ItemDto> result = new HashMap<>();

        albums.forEach(album -> {
            final Item cover = covers.get(album.getId());

            if (cover != null) {
                result.put(album.getUuid(), views.toDto(cover, context));
            }
        });
        return result;
    }

    /**
     * How many items outside the trash of each album have each visibility of their own, for editors: a fixed number of
     * queries for any number of albums.
     */
    @Transactional(readOnly = true)
    public Map<UUID, List<VisibilityCount>> visibilityCounts(final Collection<UUID> albumIds) {
        viewerService.current().requireEditor();

        final Map<UUID, Map<Visibility, Integer>> counts = new HashMap<>();

        // Every album has every visibility, with 0 for none; one query for the whole page of albums
        albumIds.forEach(id -> {
            final Map<Visibility, Integer> perVisibility = new EnumMap<>(Visibility.class);

            for (final Visibility visibility : Visibility.values()) {
                // Only albums are for participants
                if (visibility != Visibility.PARTICIPANTS) {
                    perVisibility.put(visibility, 0);
                }
            }
            counts.put(id, perVisibility);
        });
        if (!albumIds.isEmpty()) {
            for (final Object[] row : repository.countVisibilityByAlbum(albumIds)) {
                counts.get((UUID) row[0]).put((Visibility) row[1], ((Number) row[2]).intValue());
            }
        }

        final Map<UUID, List<VisibilityCount>> result = new LinkedHashMap<>();

        counts.forEach((id, perVisibility) -> result.put(id,
                perVisibility.entrySet().stream().map(entry -> new VisibilityCount(entry.getKey(), entry.getValue())).toList()));
        return result;
    }

    /**
     * Items taken on today's date in earlier years that the viewer may see, newest first.
     */
    @Transactional(readOnly = true)
    public List<ItemDto> thisDayInHistory(final int limit) {
        final Viewer viewer = viewerService.current();
        final LocalDate today = LocalDate.now(clock);
        final Specification<Item> onThisDay = (root, query, builder) -> {
            final Expression<LocalDateTime> taken = root.get("takenAt");

            return builder.and(
                    builder.equal(builder.function("MONTH", Integer.class, taken), today.getMonthValue()),
                    builder.equal(builder.function("DAY", Integer.class, taken), today.getDayOfMonth()),
                    builder.lessThan(taken, today.withDayOfYear(1).atStartOfDay()));
        };

        return toDtos(repository.findAll(ItemSpecifications.visibleTo(viewer).and(onThisDay),
                PageRequest.of(0, Math.clamp(limit, 1, MAX_IDS), Sort.by(Sort.Order.desc("takenAt"), Sort.Order.desc("id")))).getContent(), viewer);
    }

    /**
     * Items visible to the viewer among the given ones, in that order, for search.
     */
    @Transactional(readOnly = true)
    public List<ItemDto> visibleAmong(final List<Long> ids, final Viewer viewer, final @Nullable Specification<Item> filter, final int limit) {
        if (ids.isEmpty()) {
            return List.of();
        }

        Specification<Item> specification = ItemSpecifications.visibleTo(viewer).and((root, query, builder) -> root.get("id").in(ids));

        if (filter != null) {
            specification = specification.and(filter);
        }

        final Map<Long, Item> found = repository.findAll(specification).stream().collect(Collectors.toMap(Item::getId, Function.identity()));

        return toDtos(ids.stream().map(found::get).filter(Objects::nonNull).limit(limit).toList(), viewer);
    }

    @Transactional(readOnly = true)
    public List<UnsortedDay> unsorted() {
        final Viewer viewer = viewerService.current();

        viewer.requireEditor();

        final Map<@Nullable LocalDate, List<Item>> days = new LinkedHashMap<>();

        for (final Item item : repository.findByAlbumIsNullAndTrashedAtIsNullOrderByTakenAtAscIdAsc()) {
            days.computeIfAbsent(item.getTakenAt() == null ? null : item.getTakenAt().toLocalDate(), _ -> new ArrayList<>()).add(item);
        }

        final ItemViews.Context context = views.context(viewer);
        final List<UnsortedDay> result = new ArrayList<>();

        days.forEach((day, items) -> result.add(new UnsortedDay(day == null ? null : day.toString(),
                items.stream().map(item -> views.toDto(item, context)).toList())));
        return result;
    }

    @Transactional(readOnly = true)
    public List<ItemDto> trashed() {
        final Viewer viewer = viewerService.current();

        viewer.requireEditor();
        return toDtos(repository.findByTrashedAtIsNotNullOrderByTrashedAtDesc(), viewer);
    }

    @Transactional(readOnly = true)
    public List<ItemDto> failed() {
        final Viewer viewer = viewerService.current();

        viewer.requireAdmin();
        return toDtos(repository.findByStatus(ItemStatus.FAILED), viewer);
    }

    // ---------------------------------------------------------------------------------------------- editing

    private List<Item> editable(final Collection<UUID> ids) {
        if (ids.size() > MAX_BULK) {
            throw new BadRequestException("error.item.tooMany", MAX_BULK);
        }

        final List<Item> items = repository.findByUuidIn(ids);

        if (items.size() != new HashSet<>(ids).size()) {
            throw new ResourceNotFoundException("error.item.notFound", ids);
        }
        return items;
    }

    /**
     * Sends finished uploads to Immich as members' items of the album.
     */
    public List<UploadResult> add(final UUID albumId, final List<String> uploadIds) {
        final Viewer viewer = viewerService.current();

        viewer.requireEditor();

        final Album album = albumRepository.findByUuid(albumId).orElseThrow(() -> new ResourceNotFoundException(Album.class, albumId));

        return intake.add(album, uploadIds, viewer, false);
    }

    public ItemDto replaceFile(final UUID id, final String uploadId) {
        return intake.replaceFile(id, uploadId, viewerService.current());
    }

    @Transactional
    public ItemDto update(final UUID id, final ItemInput input) {
        final Viewer viewer = viewerService.current();

        viewer.requireEditor();

        final Item item = editable(List.of(id)).getFirst();

        if ((input.latitude() == null) != (input.longitude() == null)
                || (input.latitude() != null && (Math.abs(input.latitude()) > 90 || Math.abs(input.longitude()) > 180))) {
            throw new BadRequestException("error.item.position");
        }
        item.setCaption(StringUtils.hasText(input.caption()) ? input.caption().strip() : null);
        item.setPhotographer(text(input.photographer()));
        item.setTakenAt(taken(input.takenAt()));
        item.setLatitude(input.latitude());
        item.setLongitude(input.longitude());
        auditService.record("UPDATE", "ITEM", item.getUuid(), StoredText.of("audit.item.update", describe(item)));
        return views.toDto(item, viewer);
    }

    /**
     * Changes what is given for every item. Items an open report hides keep their visibility until it is handled, and are
     * counted as skipped; an item moved to another album stops being its old album's cover. Items leave an album for
     * participants for one more people see only when confirmed (widerAudience).
     */
    @Transactional
    public ItemsUpdateResult updateAll(final List<UUID> ids, final ItemsInput input, final boolean widerAudience) {
        final Viewer viewer = viewerService.current();

        viewer.requireEditor();
        if (input.visibility() == Visibility.PARTICIPANTS) {
            throw new BadRequestException("error.item.participants");
        }

        final List<Item> items = editable(ids);
        final Album album = input.albumId() == null ? null : albumRepository.findByUuid(input.albumId())
                .orElseThrow(() -> new ResourceNotFoundException(Album.class, input.albumId()));

        if (album != null) {
            WiderAudience.requireConfirmed(items.stream().map(Item::getAlbum).filter(Objects::nonNull).toList(), album, widerAudience);
        }

        final Set<Long> hidden = input.visibility() == null || items.isEmpty() ? Set.of() : repository.findHiddenByOpenReports(items);
        final LocalDate day = takenDay(input.takenDate());

        for (final Item item : items) {
            if (input.caption() != null) {
                item.setCaption(StringUtils.hasText(input.caption()) ? input.caption().strip() : null);
            }
            if (input.photographer() != null) {
                item.setPhotographer(text(input.photographer()));
            }
            if (input.visibility() != null && !hidden.contains(item.getId())) {
                item.setVisibility(input.visibility());
            }
            if (album != null) {
                moveTo(item, album);
            }
            if (day != null) {
                item.setTakenAt(day.atTime(item.getTakenAt() == null ? LocalTime.NOON : item.getTakenAt().toLocalTime()));
            }
        }

        final List<StoredText> changes = new ArrayList<>();

        if (input.caption() != null || input.photographer() != null) {
            changes.add(StoredText.of("audit.item.change.text"));
        }
        if (input.visibility() != null) {
            changes.add(StoredText.of("audit.item.change.visibility." + input.visibility().name()));
        }
        if (album != null) {
            changes.add(StoredText.of("audit.item.change.album", album.getTitle()));
        }
        if (day != null) {
            changes.add(StoredText.of("audit.item.change.date", day));
        }

        final StoredText changed = changes.stream().reduce((a, b) -> StoredText.of("audit.list", a, b)).orElse(StoredText.of("audit.item.change.none"));

        for (final Item item : items) {
            auditService.record(input.visibility() != null ? "VISIBILITY" : "UPDATE", "ITEM", item.getUuid(),
                    StoredText.of("audit.item.change", describe(item), changed));
        }
        return new ItemsUpdateResult(toDtos(items, viewer), hidden.size());
    }

    /**
     * Moves the item to the album; it stops being its old album's cover.
     */
    public static void moveTo(final Item item, final Album album) {
        final Album old = item.getAlbum();

        if (old != null && !old.getId().equals(album.getId()) && item.getId().equals(old.getCoverItemId())) {
            old.setCoverItemId(null);
        }
        item.setAlbum(album);
    }

    @Transactional
    public List<ItemDto> trash(final List<UUID> ids) {
        final Viewer viewer = viewerService.current();

        viewer.requireEditor();

        final List<Item> items = editable(ids);

        for (final Item item : items) {
            if (!item.isTrashed()) {
                item.setTrashedAt(clock.instant());
                auditService.record("TRASH", "ITEM", item.getUuid(), StoredText.of("audit.item.trash", describe(item)));
            }
        }
        return toDtos(items, viewer);
    }

    @Transactional
    public List<ItemDto> restore(final List<UUID> ids) {
        final Viewer viewer = viewerService.current();

        viewer.requireEditor();

        final List<Item> items = editable(ids);

        for (final Item item : items) {
            if (item.isTrashed()) {
                item.setTrashedAt(null);
                auditService.record("RESTORE", "ITEM", item.getUuid(), StoredText.of("audit.item.restore", describe(item)));
            }
        }
        return toDtos(items, viewer);
    }

    /**
     * Deletes trashed items with their files.
     */
    @Transactional
    public void delete(final List<UUID> ids) {
        viewerService.current().requireAdmin();

        final List<Item> items = editable(ids);

        if (items.stream().anyMatch(item -> !item.isTrashed())) {
            throw new BadRequestException("error.item.notTrashed");
        }
        deleteWithFiles(items);
        items.forEach(item -> auditService.record("DELETE", "ITEM", item.getUuid(), StoredText.of("audit.item.delete", describe(item))));
    }

    /**
     * Deletes items and their files in Immich, clearing them as covers.
     */
    public void deleteWithFiles(final List<Item> items) {
        immichClient.delete(items.stream().map(Item::getImmichAssetId).filter(Objects::nonNull).toList());
        for (final Item item : items) {
            if (item.getAlbum() != null && item.getId().equals(item.getAlbum().getCoverItemId())) {
                item.getAlbum().setCoverItemId(null);
            }
        }
        repository.deleteAll(items);
    }

    /**
     * Deletes every trashed album and item with their files.
     */
    @Transactional
    public void emptyTrash() {
        viewerService.current().requireAdmin();

        final List<Item> items = repository.findByTrashedAtIsNotNullOrderByTrashedAtDesc();
        final List<Album> albums = albumService.trashedAlbums();

        deleteWithFiles(items);
        albums.forEach(album -> albumService.deleteWithItems(album, false));
        auditService.record("DELETE", "TRASH", null, StoredText.of("audit.trash.empty", albums.size(), items.size()));
    }

    /**
     * Starts one of Immich's jobs again for the items; those the processing poll gave up on are followed again.
     */
    @Transactional
    public void runImmichJob(final List<UUID> ids, final ImmichJob job) {
        viewerService.current().requireAdmin();

        final List<Item> items = editable(ids);

        immichClient.runAssetJob(items.stream().map(Item::getImmichAssetId).filter(Objects::nonNull).toList(), job.immichName());
        items.stream()
                .filter(item -> item.getFailure() == ItemFailure.NOT_PROCESSED && item.getImmichAssetId() != null)
                .forEach(item -> {
                    item.setStatus(ItemStatus.PROCESSING);
                    item.setFailure(null);
                    item.setProcessingSince(clock.instant());
                });
    }
}
