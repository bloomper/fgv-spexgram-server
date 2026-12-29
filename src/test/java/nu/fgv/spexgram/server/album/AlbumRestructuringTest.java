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

import nu.fgv.spexgram.server.TestCallers;
import nu.fgv.spexgram.server.audit.AuditService;
import nu.fgv.spexgram.server.item.Item;
import nu.fgv.spexgram.server.item.ItemRepository;
import nu.fgv.spexgram.server.util.error.WiderAudienceException;
import nu.fgv.spexgram.server.visibility.Viewer;
import nu.fgv.spexgram.server.visibility.ViewerService;
import nu.fgv.spexgram.server.visibility.Visibility;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static nu.fgv.spexgram.server.util.TestUuids.uuid;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.when;

/**
 * Merging albums and splitting one: what moves, what the target gets, and what is refused.
 *
 * @author Anders Jacobsson
 * @since 1.0
 */
@ExtendWith(MockitoExtension.class)
class AlbumRestructuringTest {

    private static final AlbumKind EVENT = new AlbumKind();

    @Mock
    private AlbumRepository repository;
    @Mock
    private ItemRepository itemRepository;
    @Mock
    private AlbumKindService kindService;
    @Mock
    private ViewerService viewerService;
    @Mock
    private AuditService auditService;

    private AlbumRestructuring restructuring;

    @BeforeEach
    void setUp() {
        restructuring = new AlbumRestructuring(repository, itemRepository, kindService, viewerService, auditService,
                Clock.fixed(Instant.parse("2026-12-09T10:00:00Z"), ZoneOffset.UTC));
        lenient().when(viewerService.current()).thenReturn(new Viewer(Viewer.Kind.EDITOR, TestCallers.editor()));
    }

    private Album album(final long id, final String title) {
        final Album album = new Album();

        album.setId(id);
        album.setUuid(uuid((int) id));
        album.setTitle(title);
        album.setKind(EVENT);
        album.setVisibility(Visibility.MEMBERS);
        lenient().when(repository.findByUuid(album.getUuid())).thenReturn(Optional.of(album));
        return album;
    }

    private Item item(final long id, final Album album) {
        final Item item = new Item();

        item.setId(id);
        item.setUuid(uuid(1000 + (int) id));
        item.setAlbum(album);
        item.setVisibility(Visibility.PUBLIC);
        return item;
    }

    private static SpexRef spex(final int id) {
        final SpexRef ref = new SpexRef();

        ref.setId(uuid(id));
        return ref;
    }

    @Test
    void mergeMovesEveryItemAndGivesTheTargetWhatItLacksAndTrashesTheOthers() {
        final Album target = album(1, "Snorre 2022");
        final Album other = album(2, "Snorre 2022 – Lina");
        final Item mine = item(11, target);
        final Item theirs = item(21, other);
        final Item trashed = item(22, other);

        trashed.setTrashedAt(Instant.parse("2026-12-01T00:00:00Z"));
        target.setDateFrom(LocalDate.of(2022, 4, 10));
        target.setDateTo(LocalDate.of(2022, 4, 10));
        other.setDateFrom(LocalDate.of(2022, 4, 2));
        other.setDateTo(LocalDate.of(2022, 4, 20));
        other.setPlace("Stenhammarsalen");
        other.setCoverItemId(21L);
        other.getSpex().add(spex(7));
        target.getSpex().add(spex(7));
        other.getSpex().add(spex(8));
        when(itemRepository.findByAlbum(other)).thenReturn(List.of(theirs, trashed));

        final AlbumRestructuring.MergeResult result = restructuring.merge(target.getUuid(), List.of(other.getUuid(), target.getUuid()), false);

        assertThat(result).isEqualTo(new AlbumRestructuring.MergeResult(target.getUuid(), 2, 1));
        assertThat(theirs.getAlbum()).isSameAs(target);
        assertThat(trashed.getAlbum()).isSameAs(target);
        assertThat(mine.getAlbum()).isSameAs(target);
        assertThat(theirs.getVisibility()).isEqualTo(Visibility.PUBLIC);
        assertThat(target.getDateFrom()).isEqualTo(LocalDate.of(2022, 4, 2));
        assertThat(target.getDateTo()).isEqualTo(LocalDate.of(2022, 4, 20));
        assertThat(target.getPlace()).isEqualTo("Stenhammarsalen");
        assertThat(target.getSpex()).extracting(SpexRef::getId).containsExactly(uuid(7), uuid(8));
        assertThat(target.getCoverItemId()).isEqualTo(21L);
        assertThat(other.getCoverItemId()).isNull();
        assertThat(other.getTrashedAt()).isEqualTo(Instant.parse("2026-12-09T10:00:00Z"));
        assertThat(target.getTrashedAt()).isNull();
    }

    @Test
    void mergeNeedsAnotherAlbumAndRefusesSuggestionsAndTrashedAlbums() {
        final Album target = album(1, "A");
        final Album suggested = album(2, "B");
        final Album trashed = album(3, "C");

        suggested.setSuggestedBy("someone");
        trashed.setTrashedAt(Instant.parse("2026-12-01T00:00:00Z"));

        assertThatThrownBy(() -> restructuring.merge(target.getUuid(), List.of(target.getUuid()), false))
                .hasMessageContaining("error.album.mergeNothing");
        assertThatThrownBy(() -> restructuring.merge(target.getUuid(), List.of(suggested.getUuid()), false))
                .hasMessageContaining("error.album.suggested");
        assertThatThrownBy(() -> restructuring.merge(target.getUuid(), List.of(trashed.getUuid()), false))
                .hasMessageContaining("error.album.trashed");
    }

    private Album participants(final long id, final String title, final int... spex) {
        final Album album = album(id, title);

        album.setVisibility(Visibility.PARTICIPANTS);
        for (final int ref : spex) {
            album.getSpex().add(spex(ref));
        }
        return album;
    }

    @Test
    void mergingAnAlbumForParticipantsIntoOneMorePeopleSeeIsRefusedUntilConfirmed() {
        final Album party = participants(1, "Fest", 7);
        final Album members = album(2, "Föreställning");
        final Album open = album(3, "Öppet");
        final Album others = participants(4, "Annan fest", 7, 8);
        final Item photo = item(11, party);

        open.setVisibility(Visibility.PUBLIC);
        when(itemRepository.findByAlbum(party)).thenReturn(List.of(photo));

        assertThatThrownBy(() -> restructuring.merge(members.getUuid(), List.of(party.getUuid()), false))
                .isInstanceOf(WiderAudienceException.class).hasMessageContaining("error.album.wider.MEMBERS");
        assertThatThrownBy(() -> restructuring.merge(open.getUuid(), List.of(party.getUuid()), false))
                .isInstanceOf(WiderAudienceException.class).hasMessageContaining("error.album.wider.PUBLIC");
        // For participants too, but also of a spex the party was not about
        assertThatThrownBy(() -> restructuring.merge(others.getUuid(), List.of(party.getUuid()), false))
                .isInstanceOf(WiderAudienceException.class).hasMessageContaining("error.album.wider.PARTICIPANTS");
        assertThat(photo.getAlbum()).isSameAs(party);
        assertThat(party.getTrashedAt()).isNull();

        assertThat(restructuring.merge(members.getUuid(), List.of(party.getUuid()), true).moved()).isEqualTo(1);
        assertThat(photo.getAlbum()).isSameAs(members);
    }

    @Test
    void mergingIntoAnAlbumForParticipantsKeepsWhoSeesIt() {
        final Album party = participants(1, "Fest", 7);
        final Album same = participants(2, "Fest – Lina", 7, 8);
        final Album members = album(3, "Föreställning");

        members.getSpex().add(spex(9));

        // Fewer see the others' items there, and the target's stay between those active in its own spex
        restructuring.merge(party.getUuid(), List.of(same.getUuid(), members.getUuid()), false);

        assertThat(party.getSpex()).extracting(SpexRef::getId).containsExactly(uuid(7));
        assertThat(party.getVisibility()).isEqualTo(Visibility.PARTICIPANTS);
    }

    @Test
    void anAlbumSplitFromOneForParticipantsIsForThemToo() {
        final Album party = participants(1, "Fest", 7);
        final Item stays = item(11, party);
        final Item goes = item(12, party);

        when(itemRepository.findByAlbumAndTrashedAtIsNull(party)).thenReturn(List.of(stays, goes));

        restructuring.split(party.getUuid(), List.of(goes.getUuid()), "Efterfest", null);

        assertThat(goes.getAlbum().getVisibility()).isEqualTo(Visibility.PARTICIPANTS);
        assertThat(goes.getAlbum().getSpex()).extracting(SpexRef::getId).containsExactly(uuid(7));
    }

    @Test
    void splitMovesTheChosenItemsToANewUnpublishedAlbumOnTheSameDatesAndSpex() {
        final Album source = album(1, "Ask och Embla 2025");
        final Item stays = item(11, source);
        final Item goes = item(12, source);
        final Item alsoGoes = item(13, source);

        source.setDateFrom(LocalDate.of(2025, 4, 1));
        source.setPlace("Valand");
        source.getSpex().add(spex(5));
        source.setCoverItemId(12L);
        source.setVisibility(Visibility.PUBLIC);
        when(itemRepository.findByAlbumAndTrashedAtIsNull(source)).thenReturn(List.of(stays, goes, alsoGoes));

        final UUID created = restructuring.split(source.getUuid(), List.of(goes.getUuid(), alsoGoes.getUuid()), " Ask och Embla – repetition ", null);

        assertThat(created).isNotNull();
        assertThat(goes.getAlbum()).isSameAs(alsoGoes.getAlbum()).isNotSameAs(source);
        assertThat(stays.getAlbum()).isSameAs(source);
        assertThat(goes.getAlbum().getTitle()).isEqualTo("Ask och Embla – repetition");
        assertThat(goes.getAlbum().getVisibility()).isEqualTo(Visibility.UNPUBLISHED);
        assertThat(goes.getAlbum().getDateFrom()).isEqualTo(LocalDate.of(2025, 4, 1));
        assertThat(goes.getAlbum().getPlace()).isEqualTo("Valand");
        assertThat(goes.getAlbum().getSpex()).extracting(SpexRef::getId).containsExactly(uuid(5));
        // The cover went with its item
        assertThat(source.getCoverItemId()).isNull();
    }

    @Test
    void splitRefusesToMoveEverythingNothingOrAnUnknownItem() {
        final Album source = album(1, "A");
        final Item one = item(11, source);
        final Item two = item(12, source);

        when(itemRepository.findByAlbumAndTrashedAtIsNull(source)).thenReturn(List.of(one, two));

        assertThatThrownBy(() -> restructuring.split(source.getUuid(), List.of(one.getUuid(), two.getUuid()), "N", null))
                .hasMessageContaining("error.album.splitAll");
        assertThatThrownBy(() -> restructuring.split(source.getUuid(), List.of(), "N", null))
                .hasMessageContaining("error.album.splitItems");
        assertThatThrownBy(() -> restructuring.split(source.getUuid(), List.of(uuid(99)), "N", null))
                .hasMessageContaining("error.album.splitItems");
        assertThatThrownBy(() -> restructuring.split(source.getUuid(), List.of(one.getUuid()), " ", null))
                .hasMessageContaining("error.album.splitTitle");
    }
}
