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


package nu.fgv.spexgram.server.album;

import jakarta.persistence.criteria.Join;
import jakarta.persistence.criteria.JoinType;
import jakarta.persistence.criteria.Predicate;
import nu.fgv.spexgram.server.album.AlbumDtos.AlbumDto;
import nu.fgv.spexgram.server.album.AlbumDtos.AlbumFilter;
import nu.fgv.spexgram.server.album.AlbumDtos.AlbumInput;
import nu.fgv.spexgram.server.album.AlbumDtos.AlbumPage;
import nu.fgv.spexgram.server.album.AlbumDtos.AlbumSpexDto;
import nu.fgv.spexgram.server.album.AlbumDtos.AlbumToPublish;
import nu.fgv.spexgram.server.album.AlbumDtos.AlbumVisibilityResult;
import nu.fgv.spexgram.server.album.AlbumDtos.AlbumsPublishResult;
import nu.fgv.spexgram.server.album.AlbumDtos.CategoryDto;
import nu.fgv.spexgram.server.album.AlbumDtos.PlaceDto;
import nu.fgv.spexgram.server.audit.AuditService;
import nu.fgv.spexgram.server.contribution.SuggestionOutcomes;
import nu.fgv.spexgram.server.util.StoredText;
import nu.fgv.spexgram.server.immich.ImmichClient;
import nu.fgv.spexgram.server.item.ContributionStatus;
import nu.fgv.spexgram.server.item.Item;
import nu.fgv.spexgram.server.item.ItemRepository;
import nu.fgv.spexgram.server.item.ItemSpecifications;
import nu.fgv.spexgram.server.item.ItemViews;
import nu.fgv.spexgram.server.spex.SpexDto;
import nu.fgv.spexgram.server.spex.SpexService;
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
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * Albums: browsing what the viewer may see, and creating, editing, publishing and trashing them for editors.
 *
 * @author Anders Jacobsson
 * @since 1.0
 */
@Service
public class AlbumService {

    static final int MAX_SPEX = 10;
    /**
     * How far from today's date a premiere may be to be remembered.
     */
    static final int MAX_PREMIERE_DAYS = 31;
    /**
     * The largest page of albums for visitors and members; with up to 100 items each, a query stays bounded.
     */
    static final int MAX_PAGE = 50;
    /**
     * The largest page for editors, whose album pickers list every album.
     */
    static final int MAX_EDITOR_PAGE = 500;
    /**
     * The most albums one call publishes by id.
     */
    static final int MAX_BULK = 1000;
    static final int MAX_TEXT = 255;
    private static final Sort NEWEST_FIRST = Sort.by(Sort.Order.desc("dateFrom").nullsLast(), Sort.Order.desc("createdAt"), Sort.Order.desc("id"));

    private final AlbumRepository repository;
    private final ItemRepository itemRepository;
    private final AlbumKindService kindService;
    private final SpexService spexService;
    private final ViewerService viewerService;
    private final AuditService auditService;
    private final ImmichClient immichClient;
    private final SuggestionOutcomes suggestions;
    private final Clock clock;

    @SuppressWarnings("java:S107")
    public AlbumService(final AlbumRepository repository, final ItemRepository itemRepository,
                        final AlbumKindService kindService, final SpexService spexService,
                        final ViewerService viewerService, final AuditService auditService,
                        final ImmichClient immichClient, final SuggestionOutcomes suggestions,
                        final Clock clock) {
        this.repository = repository;
        this.itemRepository = itemRepository;
        this.kindService = kindService;
        this.spexService = spexService;
        this.viewerService = viewerService;
        this.auditService = auditService;
        this.immichClient = immichClient;
        this.suggestions = suggestions;
        this.clock = clock;
    }

    public static AlbumDto toDto(final Album album) {
        return new AlbumDto(album.getUuid(), album.getTitle(), AlbumKindService.toDto(album.getKind()),
                album.getSpex().stream().map(ref -> AlbumSpexDto.of(ref, null)).toList(),
                album.getDateFrom() == null ? null : album.getDateFrom().toString(),
                album.getDateTo() == null ? null : album.getDateTo().toString(),
                album.getPlace(), album.getDescription(), album.getVisibility(), album.isParticipantsOnly(), album.getSuggestedBy() != null,
                album.getCoverItemId(), album.getTrashedAt(), Objects.requireNonNull(album.getCreatedAt()),
                album.getLastModifiedAt());
    }

    static @Nullable String text(final @Nullable String value, final int max) {
        if (!StringUtils.hasText(value)) {
            return null;
        }
        if (value.strip().length() > max) {
            throw new BadRequestException("error.album.tooLong", max);
        }
        return value.strip();
    }

    public static @Nullable LocalDate date(final @Nullable String value) {
        if (!StringUtils.hasText(value)) {
            return null;
        }
        try {
            return LocalDate.parse(value.strip());
        } catch (final DateTimeParseException e) {
            throw new BadRequestException("error.album.date");
        }
    }

    private static Specification<Album> filtered(final @Nullable AlbumFilter filter, final Viewer viewer) {
        final Specification<Album> visible = ItemSpecifications.albumsVisibleTo(viewer);

        if (filter == null) {
            return visible;
        }
        return visible.and((root, query, builder) -> {
            final List<Predicate> predicates = new ArrayList<>();

            if (filter.kindId() != null) {
                predicates.add(builder.equal(root.get("kind").get("uuid"), filter.kindId()));
            }
            if (filter.visibility() != null && viewer.isEditor()) {
                predicates.add(builder.equal(root.get("visibility"), filter.visibility()));
            }
            if (StringUtils.hasText(filter.place())) {
                predicates.add(builder.equal(builder.lower(root.get("place")), filter.place().strip().toLowerCase(Locale.ROOT)));
            }
            if (filter.categoryId() != null || filter.spexId() != null || filter.year() != null || filter.decade() != null) {
                final Join<Album, SpexRef> spex = root.join("spex", JoinType.LEFT);

                Objects.requireNonNull(query).distinct(true);
                if (filter.categoryId() != null) {
                    predicates.add(builder.equal(spex.get("categoryId"), filter.categoryId()));
                }
                if (filter.spexId() != null) {
                    predicates.add(builder.or(builder.equal(spex.get("id"), filter.spexId()), builder.equal(spex.get("parentId"), filter.spexId())));
                }
                if (filter.year() != null) {
                    predicates.add(builder.or(builder.equal(spex.get("year"), filter.year()),
                            builder.between(root.get("dateFrom"), LocalDate.of(filter.year(), 1, 1), LocalDate.of(filter.year(), 12, 31))));
                }
                if (filter.decade() != null) {
                    final int from = Math.floorDiv(filter.decade(), 10) * 10;

                    predicates.add(builder.or(builder.between(spex.get("year"), from, from + 9),
                            builder.between(root.get("dateFrom"), LocalDate.of(from, 1, 1), LocalDate.of(from + 9, 12, 31))));
                }
            }
            return builder.and(predicates.toArray(Predicate[]::new));
        });
    }

    /**
     * The year an album is listed under: its main spex's, else its date's.
     */
    static @Nullable Integer year(final Album album) {
        final SpexRef main = album.mainSpex();

        if (main != null && main.getYear() != null) {
            return main.getYear();
        }
        return album.getDateFrom() == null ? null : album.getDateFrom().getYear();
    }

    // ---------------------------------------------------------------------------------------------- reading

    private static int maxPage(final Viewer viewer) {
        return viewer.isEditor() ? MAX_EDITOR_PAGE : MAX_PAGE;
    }

    @Transactional(readOnly = true)
    public AlbumPage albums(final @Nullable AlbumFilter filter, final int page, final int size) {
        return albums(filter, page, size, viewerService.current());
    }

    /**
     * The albums the given viewer may see, e.g. {@link Viewer#visitor()} for MCP, which shows only public albums.
     */
    @Transactional(readOnly = true)
    public AlbumPage albums(final @Nullable AlbumFilter filter, final int page, final int size, final Viewer viewer) {
        final int p = Math.max(page, 0);
        final int s = Math.clamp(size, 1, maxPage(viewer));
        final Page<Album> albums = repository.findAll(filtered(filter, viewer), PageRequest.of(p, s, NEWEST_FIRST));

        return new AlbumPage(albums.getContent().stream().map(AlbumService::toDto).toList(), albums.getTotalElements(), p, s);
    }

    @Transactional(readOnly = true)
    public @Nullable AlbumDto album(final UUID id) {
        return album(id, viewerService.current());
    }

    @Transactional(readOnly = true)
    public @Nullable AlbumDto album(final UUID id, final Viewer viewer) {
        return repository.findByUuid(id).filter(album -> ItemViews.canSee(album, viewer)).map(AlbumService::toDto).orElse(null);
    }

    @Transactional(readOnly = true)
    public List<AlbumDto> recent(final int limit) {
        final Viewer viewer = viewerService.current();

        return repository.findAll(ItemSpecifications.albumsVisibleTo(viewer),
                        PageRequest.of(0, Math.clamp(limit, 1, maxPage(viewer)), Sort.by(Sort.Order.desc("createdAt"), Sort.Order.desc("id"))))
                .stream().map(AlbumService::toDto).toList();
    }

    /**
     * The albums of a spex and its revivals, oldest first, for spex pages here and in Spexipedia.
     */
    @Transactional(readOnly = true)
    public List<AlbumDto> spexAlbums(final UUID spexId) {
        final Viewer viewer = viewerService.currentForSpexipedia();

        return repository.findAll(filtered(new AlbumFilter(null, null, spexId, null, null), viewer)).stream()
                .sorted(Comparator.comparing((Album album) -> album.getDateFrom() == null ? LocalDate.MAX : album.getDateFrom())
                        .thenComparing(Album::getId))
                .map(AlbumService::toDto)
                .toList();
    }

    /**
     * The ids of the albums the viewer may see that match the filter, for narrowing searches of items.
     */
    @Transactional(readOnly = true)
    public Set<Long> albumIds(final @Nullable AlbumFilter filter, final Viewer viewer) {
        return repository.findAll(filtered(filter, viewer)).stream().map(Album::getId).collect(Collectors.toSet());
    }

    /**
     * The albums among the ids the viewer may see, in that order, for search.
     */
    @Transactional(readOnly = true)
    public List<AlbumDto> visibleAmong(final List<Long> ids, final Viewer viewer, final int limit) {
        if (ids.isEmpty()) {
            return List.of();
        }

        final Map<Long, Album> found = repository.findAll(ItemSpecifications.albumsVisibleTo(viewer)
                        .and((root, query, builder) -> root.get("id").in(ids))).stream()
                .collect(Collectors.toMap(Album::getId, album -> album));

        return ids.stream().map(found::get).filter(Objects::nonNull).limit(limit).map(AlbumService::toDto).toList();
    }

    private List<Album> visibleAlbums() {
        return visibleAlbums(viewerService.current());
    }

    private List<Album> visibleAlbums(final Viewer viewer) {
        return repository.findAll(ItemSpecifications.albumsVisibleTo(viewer));
    }

    @Transactional(readOnly = true)
    public List<CategoryDto> categories() {
        final Map<UUID, String> names = new LinkedHashMap<>();
        final Map<UUID, Set<Long>> albums = new LinkedHashMap<>();

        for (final Album album : visibleAlbums()) {
            for (final SpexRef ref : album.getSpex()) {
                if (ref.getCategoryId() != null) {
                    names.putIfAbsent(ref.getCategoryId(), Objects.requireNonNullElse(ref.getCategoryName(), ""));
                    albums.computeIfAbsent(ref.getCategoryId(), _ -> new HashSet<>()).add(album.getId());
                }
            }
        }
        return names.entrySet().stream()
                .map(entry -> new CategoryDto(entry.getKey(), entry.getValue(), albums.get(entry.getKey()).size()))
                .sorted(Comparator.comparing(CategoryDto::name, String.CASE_INSENSITIVE_ORDER))
                .toList();
    }

    @Transactional(readOnly = true)
    public List<Integer> years() {
        final Set<Integer> years = new TreeSet<>(Comparator.reverseOrder());

        visibleAlbums().stream().map(AlbumService::year).filter(Objects::nonNull).forEach(years::add);
        return List.copyOf(years);
    }

    /**
     * Every spex with an album the viewer may see, newest first, with how many.
     */
    @Transactional(readOnly = true)
    public List<AlbumSpexDto> spexWithAlbums() {
        return spexWithAlbums(viewerService.current());
    }

    @Transactional(readOnly = true)
    public List<AlbumSpexDto> spexWithAlbums(final Viewer viewer) {
        final Map<UUID, SpexRef> spex = new LinkedHashMap<>();
        final Map<UUID, Integer> counts = new LinkedHashMap<>();

        for (final Album album : visibleAlbums(viewer)) {
            album.getSpex().stream().map(SpexRef::getId).distinct().forEach(id -> counts.merge(id, 1, Integer::sum));
            album.getSpex().forEach(ref -> spex.putIfAbsent(ref.getId(), ref));
        }
        return spex.values().stream()
                .sorted(Comparator.comparing((SpexRef ref) -> ref.getYear() == null ? 0 : ref.getYear()).reversed()
                        .thenComparing(ref -> Objects.requireNonNullElse(ref.getTitle(), "")))
                .map(ref -> AlbumSpexDto.of(ref, counts.get(ref.getId())))
                .toList();
    }

    /**
     * The places of the albums the viewer may see, with how many, most first; spellings that differ only in case are
     * one place, named as most of its albums name it.
     */
    @Transactional(readOnly = true)
    public List<PlaceDto> places() {
        final Map<String, Map<String, Integer>> spellings = new LinkedHashMap<>();

        for (final Album album : visibleAlbums()) {
            if (StringUtils.hasText(album.getPlace())) {
                final String place = album.getPlace().strip();

                spellings.computeIfAbsent(place.toLowerCase(Locale.ROOT), _ -> new LinkedHashMap<>()).merge(place, 1, Integer::sum);
            }
        }
        return spellings.values().stream()
                .map(names -> new PlaceDto(names.entrySet().stream().max(Map.Entry.comparingByValue()).orElseThrow().getKey(),
                        names.values().stream().mapToInt(Integer::intValue).sum()))
                .sorted(Comparator.comparing(PlaceDto::albumCount).reversed().thenComparing(PlaceDto::name, String.CASE_INSENSITIVE_ORDER))
                .toList();
    }

    /**
     * How many days the premiere's date in some year is from the day, ignoring the year; a premiere on 29 February is
     * on 28 February in other years.
     */
    static int daysFromPremiere(final LocalDate premiere, final LocalDate day) {
        int nearest = Integer.MAX_VALUE;

        for (int year = day.getYear() - 1; year <= day.getYear() + 1; year++) {
            nearest = Math.min(nearest, (int) Math.abs(ChronoUnit.DAYS.between(day, premiere.withYear(year))));
        }
        return nearest;
    }

    /**
     * Albums the viewer may see of spex whose premiere was within the days of today's date in an earlier year, as
     * memories: nearest premiere first, then the newest spex, each spex's albums oldest first.
     */
    @Transactional(readOnly = true)
    public List<AlbumDto> premiereAlbums(final int days, final int limit) {
        final Viewer viewer = viewerService.current();
        final LocalDate today = LocalDate.now(clock);
        final int window = Math.clamp(days, 0, MAX_PREMIERE_DAYS);
        final record Memory(Album album, int distance, LocalDate premiere) {
        }

        return visibleAlbums(viewer).stream()
                .flatMap(album -> album.getSpex().stream()
                        .map(SpexRef::getPremiere)
                        .filter(Objects::nonNull)
                        .filter(premiere -> premiere.getYear() < today.getYear() && daysFromPremiere(premiere, today) <= window)
                        .map(premiere -> new Memory(album, daysFromPremiere(premiere, today), premiere))
                        .min(Comparator.comparingInt(Memory::distance))
                        .stream())
                .sorted(Comparator.comparingInt(Memory::distance)
                        .thenComparing(Memory::premiere, Comparator.reverseOrder())
                        .thenComparing(memory -> memory.album().getDateFrom() == null ? LocalDate.MAX : memory.album().getDateFrom())
                        .thenComparing(memory -> memory.album().getId()))
                .limit(Math.clamp(limit, 1, maxPage(viewer)))
                .map(memory -> toDto(memory.album()))
                .toList();
    }

    @Transactional(readOnly = true)
    public List<AlbumDto> trashed() {
        viewerService.current().requireEditor();
        return repository.findByTrashedAtIsNotNullOrderByTrashedAtDesc().stream().map(AlbumService::toDto).toList();
    }

    /**
     * The album for an editor's change, or not found.
     */
    public Album editable(final UUID id) {
        viewerService.current().requireEditor();
        return repository.findByUuid(id).orElseThrow(() -> new ResourceNotFoundException(Album.class, id));
    }

    // ---------------------------------------------------------------------------------------------- editing

    @Transactional
    public AlbumDto create(final AlbumInput input) {
        viewerService.current().requireEditor();

        final Album album = new Album();

        apply(album, input, kindService.kindOrDefault(input.kindId()));
        repository.save(album);
        auditService.record("CREATE", "ALBUM", album.getUuid(), StoredText.of("audit.album.create", album.getTitle()));
        return toDto(album);
    }

    /**
     * Replaces the album's fields. A spex is added to an album for participants only when confirmed (widerAudience).
     */
    @Transactional
    public AlbumDto update(final UUID id, final AlbumInput input, final boolean widerAudience) {
        final Album album = editable(id);

        apply(album, input, input.kindId() == null ? album.getKind() : kindService.kindOrDefault(input.kindId()), widerAudience);
        auditService.record("UPDATE", "ALBUM", album.getUuid(), StoredText.of("audit.album.update", album.getTitle()));
        return toDto(album);
    }

    /**
     * Fills an album from the input; the title defaults to the main spex's title and year, plus the kind.
     */
    public void apply(final Album album, final AlbumInput input, final AlbumKind kind) {
        apply(album, input, kind, false);
    }

    private void apply(final Album album, final AlbumInput input, final AlbumKind kind, final boolean widerAudience) {
        final List<UUID> spexIds = input.spexIds() == null ? List.of() : input.spexIds().stream().distinct().toList();

        if (spexIds.size() > MAX_SPEX) {
            throw new BadRequestException("error.album.tooManySpex", MAX_SPEX);
        }

        final List<SpexRef> refs = new ArrayList<>();
        final Map<UUID, SpexRef> current = album.getSpex().stream().collect(Collectors.toMap(SpexRef::getId, ref -> ref, (a, _) -> a));

        for (final UUID spexId : spexIds) {
            // Spex the album already has keep their copies; only new ones are read from Spexipedia
            final SpexRef ref = current.containsKey(spexId) ? current.get(spexId) : copyOf(spexService.byId(spexId));

            refs.add(ref);
        }

        final String title = text(input.title(), MAX_TEXT);
        final LocalDate from = date(input.dateFrom());
        final LocalDate to = date(input.dateTo());

        if (title == null && refs.isEmpty()) {
            throw new BadRequestException("error.album.titleRequired");
        }
        if (from != null && to != null && to.isBefore(from)) {
            throw new BadRequestException("error.album.date");
        }
        if (refs.isEmpty() && album.getVisibility() == Visibility.PARTICIPANTS) {
            throw new BadRequestException("error.album.participantsWithoutSpex");
        }
        WiderAudience.beforeSpexChange(album, refs, widerAudience);
        album.getSpex().clear();
        album.getSpex().addAll(refs);
        album.setKind(kind);
        album.setTitle(title != null ? title : defaultTitle(refs.getFirst(), kind));
        album.setDateFrom(from);
        album.setDateTo(to == null || to.equals(from) ? null : to);
        album.setPlace(text(input.place(), MAX_TEXT));
        album.setDescription(StringUtils.hasText(input.description()) ? input.description().strip() : null);
    }

    private SpexRef copyOf(final SpexDto spex) {
        final SpexRef ref = new SpexRef();

        spexService.copy(spex, ref);
        return ref;
    }

    static String defaultTitle(final SpexRef spex, final AlbumKind kind) {
        final String title = Objects.requireNonNullElse(spex.getTitle(), "");

        return (spex.getYear() == null ? title : title + " " + spex.getYear()) + " – " + kind.getNameSv().toLowerCase(Locale.ROOT);
    }

    /**
     * Sets the album's visibility and, with items, its items'; items an open report hides keep theirs until it is
     * handled, and are counted as skipped. An album for participants is published for more people only when confirmed
     * (widerAudience).
     */
    @Transactional
    public AlbumVisibilityResult setVisibility(final UUID id, final Visibility visibility, final boolean items, final boolean widerAudience) {
        final Album album = editable(id);

        WiderAudience.beforePublishing(album, visibility, widerAudience);

        final ItemsToChange change = items ? itemsToChange(album, false) : ItemsToChange.NONE;

        changeVisibility(album, visibility, change.items(), items ? "audit.album.visibilityWithItems" : "audit.album.visibility");
        return new AlbumVisibilityResult(toDto(album), change.hidden());
    }

    /**
     * EDITOR. Unpublished albums waiting to be published, e.g. after an import: outside the trash, not a member's
     * suggestion waiting for review (that is reviewed as a suggestion) and not only for participants (that is published
     * from its own page, which asks who is to see it), newest first.
     */
    @Transactional(readOnly = true)
    public List<AlbumToPublish> toPublish() {
        viewerService.current().requireEditor();
        return repository.findByVisibilityAndTrashedAtIsNullAndSuggestedByIsNullAndParticipantsOnlyFalse(Visibility.UNPUBLISHED, NEWEST_FIRST).stream()
                .map(album -> {
                    final ItemsToChange change = itemsToChange(album, true);

                    return new AlbumToPublish(toDto(album), change.items().size(), change.hidden() + change.waiting());
                })
                .toList();
    }

    /**
     * EDITOR. Publishes the albums given, or without ids every album {@link #toPublish()} lists, for members or the
     * public, each with its unpublished items as {@link #setVisibility(UUID, Visibility, boolean, boolean)} sets them (audit
     * log). Contributions waiting for review and items an open report hides are left to their own review, items
     * already published keep their visibility, and albums already published, trashed, suggested or only for
     * participants are left as they are. Returns how many albums and items were published.
     */
    @Transactional
    public AlbumsPublishResult publish(final @Nullable List<UUID> ids, final Visibility visibility) {
        viewerService.current().requireEditor();
        if (visibility == Visibility.UNPUBLISHED) {
            throw new BadRequestException("error.album.publishUnpublished");
        }
        if (ids != null && ids.size() > MAX_BULK) {
            throw new BadRequestException("error.album.tooMany", MAX_BULK);
        }

        final List<Album> albums = ids == null
                ? repository.findByVisibilityAndTrashedAtIsNullAndSuggestedByIsNullAndParticipantsOnlyFalse(Visibility.UNPUBLISHED, NEWEST_FIRST)
                : ids.stream().distinct()
                .map(id -> repository.findByUuid(id).orElseThrow(() -> new ResourceNotFoundException(Album.class, id)))
                .toList();
        int published = 0;
        int items = 0;

        for (final Album album : albums) {
            if (album.getVisibility() == Visibility.UNPUBLISHED && album.getTrashedAt() == null && album.getSuggestedBy() == null
                    && !album.isParticipantsOnly()) {
                final ItemsToChange change = itemsToChange(album, true);

                changeVisibility(album, visibility, change.items(), "audit.album.publish");
                published++;
                items += change.items().size();
            }
        }
        return new AlbumsPublishResult(published, items);
    }

    /**
     * The album's items outside the trash, or only its unpublished ones, that a change of the album's visibility
     * reaches: not contributions waiting for review, nor items an open report hides until it is handled.
     *
     * @param hidden  how many an open report hides
     * @param waiting how many are contributions waiting for review
     */
    private record ItemsToChange(List<Item> items, int hidden, int waiting) {

        static final ItemsToChange NONE = new ItemsToChange(List.of(), 0, 0);
    }

    private ItemsToChange itemsToChange(final Album album, final boolean unpublishedOnly) {
        final List<Item> candidates = itemRepository.findByAlbumAndTrashedAtIsNull(album).stream()
                .filter(item -> !unpublishedOnly || item.getVisibility() == Visibility.UNPUBLISHED)
                .toList();
        final List<Item> reviewed = candidates.stream()
                .filter(item -> item.getContributionStatus() != ContributionStatus.WAITING)
                .toList();
        final Set<Long> hidden = reviewed.isEmpty() ? Set.of() : itemRepository.findHiddenByOpenReports(reviewed);

        return new ItemsToChange(reviewed.stream().filter(item -> !hidden.contains(item.getId())).toList(),
                hidden.size(), candidates.size() - reviewed.size());
    }

    private void changeVisibility(final Album album, final Visibility visibility, final List<Item> items, final String auditKey) {
        if (visibility == Visibility.PARTICIPANTS && album.getSpex().isEmpty()) {
            throw new BadRequestException("error.album.participantsWithoutSpex");
        }

        final boolean forParticipants = album.isForParticipants();

        album.setVisibility(visibility);
        // Unpublished, it still is for participants when it is published again
        album.setParticipantsOnly(forParticipants && visibility == Visibility.UNPUBLISHED);
        if (forParticipants && visibility == Visibility.MEMBERS) {
            WiderAudience.notPublic(itemRepository.findByAlbum(album), itemRepository);
        }
        if (visibility != Visibility.UNPUBLISHED) {
            // Publishing accepts a member's suggestion that waits
            suggestions.published(album, viewerService.current().requireEditor());
        }
        // An item is never for participants itself: in an album for participants, it is for members and follows the album
        final Visibility itemVisibility = visibility == Visibility.PARTICIPANTS ? Visibility.MEMBERS : visibility;

        items.forEach(item -> item.setVisibility(itemVisibility));
        auditService.record("VISIBILITY", "ALBUM", album.getUuid(),
                StoredText.of(auditKey, album.getTitle(), StoredText.of("audit.visibility." + visibility.name())));
    }


    @Transactional
    public AlbumDto setCover(final UUID id, final @Nullable UUID itemId) {
        final Album album = editable(id);

        if (itemId == null) {
            album.setCoverItemId(null);
        } else {
            final Item item = itemRepository.findByUuid(itemId)
                    .filter(found -> found.getAlbum() != null && found.getAlbum().getId().equals(album.getId()))
                    .orElseThrow(() -> new BadRequestException("error.album.cover"));

            album.setCoverItemId(item.getId());
        }
        auditService.record("UPDATE", "ALBUM", album.getUuid(), StoredText.of("audit.album.cover", album.getTitle()));
        return toDto(album);
    }

    @Transactional
    public AlbumDto trash(final UUID id) {
        final Album album = editable(id);

        if (!album.isTrashed()) {
            album.setTrashedAt(clock.instant());
            auditService.record("TRASH", "ALBUM", album.getUuid(), StoredText.of("audit.album.trash", album.getTitle()));
        }
        return toDto(album);
    }

    @Transactional
    public AlbumDto restore(final UUID id) {
        final Album album = editable(id);

        if (album.isTrashed()) {
            album.setTrashedAt(null);
            auditService.record("RESTORE", "ALBUM", album.getUuid(), StoredText.of("audit.album.restore", album.getTitle()));
        }
        return toDto(album);
    }

    /**
     * Deletes a trashed album with its items and their files, or leaves its items unsorted.
     */
    @Transactional
    public void delete(final UUID id, final boolean keepItems) {
        viewerService.current().requireAdmin();

        final Album album = repository.findByUuid(id).orElseThrow(() -> new ResourceNotFoundException(Album.class, id));

        if (!album.isTrashed()) {
            throw new BadRequestException("error.album.notTrashed");
        }
        deleteWithItems(album, keepItems);
        auditService.record("DELETE", "ALBUM", album.getUuid(),
                StoredText.of(keepItems ? "audit.album.deleteKeepItems" : "audit.album.delete", album.getTitle()));
    }

    /**
     * Deletes an album; its items are deleted with their files in Immich, or become unsorted.
     */
    public void deleteWithItems(final Album album, final boolean keepItems) {
        final List<Item> items = itemRepository.findByAlbum(album);

        if (keepItems) {
            items.forEach(item -> {
                item.setAlbum(null);
                item.setTrashedAt(null);
                item.setVisibility(Visibility.UNPUBLISHED);
            });
        } else {
            immichClient.delete(items.stream().map(Item::getImmichAssetId).filter(Objects::nonNull).toList());
            itemRepository.deleteAll(items);
        }
        album.setCoverItemId(null);
        repository.delete(album);
    }

    /**
     * The optimistic-lock version of an album or an item, or null when it is gone.
     */
    @Transactional(readOnly = true)
    public @Nullable Long recordVersion(final UUID id) {
        return repository.findByUuid(id).map(Album::getVersion)
                .or(() -> itemRepository.findByUuid(id).map(Item::getVersion))
                .orElse(null);
    }

    /**
     * EDITOR (an import's forget). Deletes an imported album that nobody has published, with its items and their
     * files in Immich, or such an item; returns whether it was deleted.
     */
    @Transactional
    public boolean forget(final UUID id) {
        viewerService.current().requireEditor();

        final Album album = repository.findByUuid(id).orElse(null);

        if (album != null) {
            if (album.getVisibility() != Visibility.UNPUBLISHED) {
                return false;
            }
            deleteWithItems(album, false);
            auditService.record("DELETE", "ALBUM", id, StoredText.of("audit.album.forgetImported", album.getTitle()));
            return true;
        }

        final Item item = itemRepository.findByUuid(id).orElse(null);

        if (item == null || item.getVisibility() != Visibility.UNPUBLISHED) {
            return false;
        }
        immichClient.delete(item.getImmichAssetId() == null ? List.of() : List.of(item.getImmichAssetId()));
        if (item.getAlbum() != null && item.getId().equals(item.getAlbum().getCoverItemId())) {
            item.getAlbum().setCoverItemId(null);
        }
        itemRepository.delete(item);
        return true;
    }

    /**
     * Every album in the trash, for emptying it.
     */
    public List<Album> trashedAlbums() {
        return repository.findByTrashedAtIsNotNullOrderByTrashedAtDesc();
    }
}
