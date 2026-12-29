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

import nu.fgv.spexgram.server.audit.AuditService;
import nu.fgv.spexgram.server.item.Item;
import nu.fgv.spexgram.server.item.ItemRepository;
import nu.fgv.spexgram.server.item.ItemService;
import nu.fgv.spexgram.server.util.StoredText;
import nu.fgv.spexgram.server.util.error.BadRequestException;
import nu.fgv.spexgram.server.util.error.ResourceNotFoundException;
import nu.fgv.spexgram.server.visibility.ViewerService;
import nu.fgv.spexgram.server.visibility.Visibility;
import org.jspecify.annotations.Nullable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * Merging albums into one and splitting one into two, for the albums an import (or a person) got wrong: one event
 * that arrived as several albums, or a folder that holds two. Only the items' album changes; their files stay in
 * Immich. Nothing is deleted: the albums a merge empties are put in the trash, where they can be restored.
 *
 * @author Anders Jacobsson
 * @since 1.0
 */
@Service
public class AlbumRestructuring {

    /** How many albums one merge takes in. */
    static final int MAX_SOURCES = 20;

    /**
     * @param albumId the album the others were merged into
     * @param moved   how many items (also those in the trash) were moved into it
     * @param trashed how many albums were put in the trash
     */
    public record MergeResult(UUID albumId, int moved, int trashed) {
    }

    private final AlbumRepository repository;
    private final ItemRepository itemRepository;
    private final AlbumKindService kindService;
    private final ViewerService viewerService;
    private final AuditService auditService;
    private final Clock clock;

    public AlbumRestructuring(final AlbumRepository repository, final ItemRepository itemRepository,
                              final AlbumKindService kindService, final ViewerService viewerService,
                              final AuditService auditService, final Clock clock) {
        this.repository = repository;
        this.itemRepository = itemRepository;
        this.kindService = kindService;
        this.viewerService = viewerService;
        this.auditService = auditService;
        this.clock = clock;
    }

    /**
     * EDITOR. Moves the items of the other albums into the target, which keeps its own fields and gets those it lacks
     * (the dates span all the albums, the spex are added), and, when it has none, the cover of the first other album
     * that has one. Items keep their own visibility. The other albums are put in the trash. An album that is a member's
     * suggestion waiting for review is left to that review. An album for participants is merged into one more people see only
     * when confirmed (widerAudience), and a target for participants does not get the others' spex, whose participants
     * would see its items.
     */
    @Transactional
    public MergeResult merge(final UUID targetId, final List<UUID> sourceIds, final boolean widerAudience) {
        viewerService.current().requireEditor();

        final List<UUID> others = sourceIds.stream().distinct().filter(id -> !id.equals(targetId)).toList();

        if (others.isEmpty()) {
            throw new BadRequestException("error.album.mergeNothing");
        }
        if (others.size() > MAX_SOURCES) {
            throw new BadRequestException("error.album.mergeTooMany", MAX_SOURCES);
        }

        final Album target = mergeable(targetId);
        final List<Album> sources = others.stream().map(this::mergeable).toList();

        WiderAudience.beforeMove(sources, target, widerAudience);

        int moved = 0;

        for (final Album source : sources) {
            final Long cover = source.getCoverItemId();

            final List<Item> items = itemRepository.findByAlbum(source);

            WiderAudience.beforeMove(items, target, widerAudience, itemRepository);
            for (final Item item : items) {
                ItemService.moveTo(item, target);
                moved++;
            }
            if (target.getCoverItemId() == null && cover != null) {
                target.setCoverItemId(cover);
            }
            fill(target, source);
            source.setTrashedAt(clock.instant());
        }
        auditService.record("UPDATE", "ALBUM", target.getUuid(), StoredText.of("audit.album.merge", target.getTitle(),
                String.valueOf(sources.size()), String.valueOf(moved)));
        return new MergeResult(target.getUuid(), moved, sources.size());
    }

    /**
     * EDITOR. Moves the items given into a new, unpublished album about the same spex, on the same dates and place, of
     * the kind given (the album's own by default). One split from an album for participants is for participants too: as an
     * unpublished one it could be published for every member with the others waiting. At least one item must stay. Returns
     * the new album.
     */
    @Transactional
    public UUID split(final UUID albumId, final List<UUID> itemIds, final String title, final @Nullable UUID kindId) {
        viewerService.current().requireEditor();
        if (title == null || title.isBlank()) {
            throw new BadRequestException("error.album.splitTitle");
        }

        final Album source = mergeable(albumId);
        final Map<UUID, Item> own = itemRepository.findByAlbumAndTrashedAtIsNull(source).stream()
                .collect(Collectors.toMap(Item::getUuid, Function.identity()));
        final List<UUID> wanted = itemIds.stream().distinct().toList();

        if (wanted.isEmpty() || !own.keySet().containsAll(wanted)) {
            throw new BadRequestException("error.album.splitItems");
        }
        if (wanted.size() == own.size()) {
            throw new BadRequestException("error.album.splitAll");
        }

        final Album created = new Album();

        created.setTitle(title.strip());
        created.setKind(kindId == null ? source.getKind() : kindService.kindOrDefault(kindId));
        created.setDateFrom(source.getDateFrom());
        created.setDateTo(source.getDateTo());
        created.setPlace(source.getPlace());
        created.setVisibility(source.getVisibility() == Visibility.PARTICIPANTS ? Visibility.PARTICIPANTS : Visibility.UNPUBLISHED);
        created.setParticipantsOnly(source.isParticipantsOnly());
        source.getSpex().forEach(ref -> created.getSpex().add(copy(ref)));
        repository.save(created);
        wanted.forEach(id -> ItemService.moveTo(own.get(id), created));
        auditService.record("CREATE", "ALBUM", created.getUuid(), StoredText.of("audit.album.split", source.getTitle(),
                created.getTitle(), String.valueOf(wanted.size())));
        return created.getUuid();
    }

    /**
     * EDITOR. Moves the items given, from any albums or unsorted, into a new album without a spex, unpublished. When some
     * of them are from albums for participants, so is the new one, about the spex those albums share, so that nobody else
     * sees them; it stays unpublished when they share none, or when some items come from an unpublished album. Returns the
     * new album.
     */
    @Transactional
    public UUID gather(final String title, final @Nullable String dateFrom, final List<UUID> itemIds) {
        viewerService.current().requireEditor();
        if (title == null || title.isBlank()) {
            throw new BadRequestException("error.album.titleRequired");
        }

        final List<UUID> wanted = itemIds.stream().distinct().toList();

        if (wanted.size() > AlbumService.MAX_BULK) {
            throw new BadRequestException("error.item.tooMany", AlbumService.MAX_BULK);
        }

        final List<Item> items = itemRepository.findByUuidIn(wanted);

        if (items.isEmpty() || items.size() != wanted.size()) {
            throw new BadRequestException("error.item.notFound");
        }

        final List<Album> sources = items.stream().map(Item::getAlbum).filter(Objects::nonNull).distinct().toList();
        final List<Album> forParticipants = sources.stream().filter(Album::isForParticipants).toList();
        final Album created = new Album();

        created.setTitle(Objects.requireNonNull(AlbumService.text(title, AlbumService.MAX_TEXT)));
        created.setKind(kindService.kindOrDefault(null));
        created.setDateFrom(AlbumService.date(dateFrom));
        created.setVisibility(Visibility.UNPUBLISHED);
        if (!forParticipants.isEmpty()) {
            forParticipants.getFirst().getSpex().stream()
                    .filter(ref -> forParticipants.stream().allMatch(album -> WiderAudience.spexIds(album).contains(ref.getId())))
                    .forEach(ref -> created.getSpex().add(copy(ref)));
        }
        repository.save(created);
        WiderAudience.beforeMove(items, created, false, itemRepository);
        if (created.isParticipantsOnly() && !created.getSpex().isEmpty()
                && sources.stream().noneMatch(album -> album.getVisibility() == Visibility.UNPUBLISHED)) {
            created.setVisibility(Visibility.PARTICIPANTS);
            created.setParticipantsOnly(false);
        }
        items.forEach(item -> ItemService.moveTo(item, created));
        auditService.record("CREATE", "ALBUM", created.getUuid(), StoredText.of("audit.album.gather", created.getTitle(),
                String.valueOf(items.size())));
        return created.getUuid();
    }

    // ------------------------------------------------------------------------------------------------ helpers

    /**
     * An album an editor may restructure: not in the trash, and not a suggestion waiting for review.
     */
    private Album mergeable(final UUID id) {
        final Album album = repository.findByUuid(id).orElseThrow(() -> new ResourceNotFoundException(Album.class, id));

        if (album.isTrashed()) {
            throw new BadRequestException("error.album.trashed");
        }
        if (album.getSuggestedBy() != null) {
            throw new BadRequestException("error.album.suggested");
        }
        return album;
    }

    private static void fill(final Album target, final Album source) {
        target.setDateFrom(earliest(target.getDateFrom(), source.getDateFrom()));
        target.setDateTo(latest(target.getDateTo(), source.getDateTo()));
        if (blank(target.getPlace())) {
            target.setPlace(source.getPlace());
        }
        if (blank(target.getDescription())) {
            target.setDescription(source.getDescription());
        }
        if (target.isForParticipants()) {
            return;
        }
        source.getSpex().stream()
                .filter(ref -> target.getSpex().size() < AlbumService.MAX_SPEX
                        && target.getSpex().stream().noneMatch(own -> own.getId().equals(ref.getId())))
                .forEach(ref -> target.getSpex().add(copy(ref)));
    }

    private static @Nullable LocalDate earliest(final @Nullable LocalDate a, final @Nullable LocalDate b) {
        return a == null ? b : b == null || a.isBefore(b) ? a : b;
    }

    private static @Nullable LocalDate latest(final @Nullable LocalDate a, final @Nullable LocalDate b) {
        return a == null ? b : b == null || a.isAfter(b) ? a : b;
    }

    private static SpexRef copy(final SpexRef ref) {
        final SpexRef copy = new SpexRef();

        copy.setId(ref.getId());
        copy.setParentId(ref.getParentId());
        copy.setTitle(ref.getTitle());
        copy.setYear(ref.getYear());
        copy.setRevival(ref.getRevival());
        copy.setCategoryId(ref.getCategoryId());
        copy.setCategoryName(ref.getCategoryName());
        copy.setPremiere(ref.getPremiere());
        return copy;
    }

    private static boolean blank(final @Nullable String text) {
        return text == null || text.isBlank();
    }
}
