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

import nu.fgv.spexgram.server.TestCallers;
import nu.fgv.spexgram.server.album.Album;
import nu.fgv.spexgram.server.album.AlbumRepository;
import nu.fgv.spexgram.server.album.AlbumService;
import nu.fgv.spexgram.server.audit.AuditService;
import nu.fgv.spexgram.server.util.StoredText;
import nu.fgv.spexgram.server.immich.ImmichClient;
import nu.fgv.spexgram.server.item.ItemDtos.ItemsInput;
import nu.fgv.spexgram.server.util.error.BadRequestException;
import nu.fgv.spexgram.server.util.error.WiderAudienceException;
import nu.fgv.spexgram.server.visibility.Viewer;
import nu.fgv.spexgram.server.visibility.ViewerService;
import nu.fgv.spexgram.server.visibility.Visibility;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentMatchers;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.domain.Specification;

import java.time.Clock;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static nu.fgv.spexgram.server.util.TestUuids.uuid;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * An album's items, count and cover as Spexipedia's service account sees them, and covers that follow their items.
 *
 * @author Anders Jacobsson
 * @since 1.0
 */
@ExtendWith(MockitoExtension.class)
class ItemServiceTest {

    private static final Viewer SPEXIPEDIA = new Viewer(Viewer.Kind.SPEXIPEDIA, TestCallers.spexipediaService());

    @Mock
    private ItemRepository repository;
    @Mock
    private AlbumRepository albumRepository;
    @Mock
    private AlbumService albumService;
    @Mock
    private ViewerService viewerService;
    @Mock
    private ItemViews views;
    @Mock
    private AuditService auditService;
    @Mock
    private ImmichClient immichClient;
    @Mock
    private ItemIntake intake;

    private ItemService service;

    private static Album album(final long id) {
        final Album album = new Album();

        album.setId(id);
        album.setUuid(uuid((int) id));
        album.setVisibility(Visibility.PUBLIC);
        return album;
    }

    private static Item item(final long id, final Album album) {
        final Item item = new Item();

        item.setId(id);
        item.setUuid(uuid(100 + (int) id));
        item.setAlbum(album);
        item.setVisibility(Visibility.PUBLIC);
        item.setStatus(ItemStatus.READY);
        return item;
    }

    private static <T> T anySpec() {
        return any();
    }

    @BeforeEach
    void setUp() {
        service = new ItemService(repository, albumRepository, albumService, viewerService, views, auditService, immichClient,
                intake, Clock.systemUTC());
        lenient().when(viewerService.currentForSpexipedia()).thenReturn(SPEXIPEDIA);
    }

    @Test
    void anAlbumsCountResolvesAsSpexipediaForItsServiceAccount() {
        final Album album = album(1);

        when(albumRepository.findByUuidIn(List.of(album.getUuid()))).thenReturn(List.of(album));
        when(repository.countByAlbum(ItemServiceTest.<Specification<Item>>anySpec(), eq(List.of(album)))).thenReturn(Map.of(album.getId(), 3L));

        assertThat(service.itemCounts(List.of(album.getUuid()))).isEqualTo(Map.of(album.getUuid(), 3));
        verify(viewerService, never()).current();
    }

    @Test
    void albumsWithoutVisibleItemsCountZeroAndUnknownOnesAreLeftOut() {
        final Album album = album(1);

        when(albumRepository.findByUuidIn(List.of(album.getUuid(), uuid(99)))).thenReturn(List.of(album));
        when(repository.countByAlbum(ItemServiceTest.<Specification<Item>>anySpec(), eq(List.of(album)))).thenReturn(Map.of());

        assertThat(service.itemCounts(List.of(album.getUuid(), uuid(99)))).isEqualTo(Map.of(album.getUuid(), 0));
    }

    @Test
    void aCoverThatWasMovedToAnotherAlbumIsNotUsed() {
        final Album album = album(1);
        final Item moved = item(7, album(2));
        final Item first = item(8, album);

        album.setCoverItemId(moved.getId());
        when(albumRepository.findByUuidIn(List.of(album.getUuid()))).thenReturn(List.of(album));
        when(repository.findAllById(Set.of(moved.getId()))).thenReturn(List.of(moved));
        when(repository.firstByAlbum(ItemServiceTest.<Specification<Item>>anySpec(), eq(List.of(album)))).thenReturn(Map.of(album.getId(), first.getId()));
        when(repository.findAllById(List.of(first.getId()))).thenReturn(List.of(first));

        assertThat(service.covers(List.of(album.getUuid()))).containsOnlyKeys(album.getUuid());

        verify(views).toDto(eq(first), ArgumentMatchers.<ItemViews.Context>any());
        verify(viewerService, never()).current();
    }

    @Test
    void aVisibleChosenCoverIsUsedWithoutLookingForTheFirstItem() {
        final Album album = album(1);
        final Item chosen = item(7, album);

        album.setCoverItemId(chosen.getId());
        when(albumRepository.findByUuidIn(List.of(album.getUuid()))).thenReturn(List.of(album));
        when(repository.findAllById(Set.of(chosen.getId()))).thenReturn(List.of(chosen));
        when(repository.firstByAlbum(ItemServiceTest.<Specification<Item>>anySpec(), eq(List.of()))).thenReturn(Map.of());

        assertThat(service.covers(List.of(album.getUuid()))).containsOnlyKeys(album.getUuid());

        verify(views).toDto(eq(chosen), ArgumentMatchers.<ItemViews.Context>any());
    }

    @Test
    void anItemMovedToAnotherAlbumStopsBeingItsOldAlbumsCover() {
        final Album old = album(1);
        final Album other = album(2);
        final Item item = item(7, old);

        old.setCoverItemId(item.getId());
        ItemService.moveTo(item, other);

        assertThat(item.getAlbum()).isSameAs(other);
        assertThat(old.getCoverItemId()).isNull();
    }

    @Test
    void visibilityCountsForManyAlbumsAreOneQueryWithZeroForNone() {
        final Album first = album(1);
        final Album second = album(2);

        when(viewerService.current()).thenReturn(new Viewer(Viewer.Kind.EDITOR, TestCallers.editor()));
        when(repository.countVisibilityByAlbum(List.of(first.getUuid(), second.getUuid())))
                .thenReturn(List.<Object[]>of(new Object[]{first.getUuid(), Visibility.UNPUBLISHED, 5L},
                        new Object[]{first.getUuid(), Visibility.PUBLIC, 2L}));

        final var counts = service.visibilityCounts(List.of(first.getUuid(), second.getUuid()));

        assertThat(counts.get(first.getUuid())).filteredOn(c -> c.count() > 0)
                .extracting(c -> c.visibility() + "=" + c.count()).containsExactlyInAnyOrder("UNPUBLISHED=5", "PUBLIC=2");
        // Every visibility an item can have; only albums are for participants
        assertThat(counts.get(second.getUuid())).extracting(c -> c.visibility())
                .containsExactly(Visibility.UNPUBLISHED, Visibility.MEMBERS, Visibility.PUBLIC);
        assertThat(counts.get(second.getUuid())).allMatch(c -> c.count() == 0);
        verify(repository, org.mockito.Mockito.times(1)).countVisibilityByAlbum(ArgumentMatchers.anyCollection());
    }

    @Test
    void anEditorSetsTheDayOfManyItemsKeepingTheirTimeOfDay() {
        final Album album = album(1);
        final Item dated = item(7, album);
        final Item undated = item(8, album);

        dated.setTakenAt(LocalDateTime.of(2001, 1, 1, 21, 30));
        when(viewerService.current()).thenReturn(new Viewer(Viewer.Kind.EDITOR, TestCallers.editor()));
        when(repository.findByUuidIn(List.of(dated.getUuid(), undated.getUuid()))).thenReturn(List.of(dated, undated));

        service.updateAll(List.of(dated.getUuid(), undated.getUuid()), new ItemsInput(null, null, null, null, "1984-02-14"), false);

        assertThat(dated.getTakenAt()).isEqualTo(LocalDateTime.of(1984, 2, 14, 21, 30));
        assertThat(undated.getTakenAt()).isEqualTo(LocalDateTime.of(1984, 2, 14, 12, 0));
        verify(auditService).record(eq("UPDATE"), eq("ITEM"), eq(dated.getUuid()), argThat(text -> text.toString().contains("audit.item.change.date") && text.toString().contains("1984-02-14")));
    }

    @Test
    void itemsLeaveAnAlbumForParticipantsForOneMorePeopleSeeOnlyWhenConfirmed() {
        final Album party = album(1);
        final Album members = album(2);
        final Album unpublished = album(3);
        final Item photo = item(7, party);
        final Item other = item(8, members);
        final List<UUID> ids = List.of(photo.getUuid(), other.getUuid());

        party.setVisibility(Visibility.PARTICIPANTS);
        members.setVisibility(Visibility.MEMBERS);
        unpublished.setVisibility(Visibility.UNPUBLISHED);
        when(viewerService.current()).thenReturn(new Viewer(Viewer.Kind.EDITOR, TestCallers.editor()));
        when(repository.findByUuidIn(ids)).thenReturn(List.of(photo, other));
        for (final Album album : List.of(party, members, unpublished)) {
            when(albumRepository.findByUuid(album.getUuid())).thenReturn(Optional.of(album));
        }

        assertThatThrownBy(() -> service.updateAll(ids, moveTo(members), false))
                .isInstanceOf(WiderAudienceException.class).hasMessageContaining("error.album.wider.MEMBERS");
        assertThat(photo.getAlbum()).isSameAs(party);

        // Within it, or to one fewer see, needs no confirmation
        service.updateAll(ids, moveTo(party), false);
        assertThat(other.getAlbum()).isSameAs(party);
        service.updateAll(ids, moveTo(members), true);
        assertThat(photo.getAlbum()).isSameAs(members);
        // Marked public, but no visitor has seen it, and the editor confirmed only the members
        assertThat(photo.getVisibility()).isEqualTo(Visibility.MEMBERS);
        photo.setAlbum(party);
        service.updateAll(ids, moveTo(unpublished), false);
        assertThat(photo.getAlbum()).isSameAs(unpublished);
        // From now on that album is for participants, so its photos leave it only when confirmed
        assertThat(unpublished.isParticipantsOnly()).isTrue();
        assertThatThrownBy(() -> service.updateAll(ids, moveTo(members), false)).isInstanceOf(WiderAudienceException.class);
    }

    private static ItemsInput moveTo(final Album album) {
        return new ItemsInput(null, null, null, album.getUuid(), null);
    }

    @Test
    void aDayThatIsNotOneIsRefused() {
        when(viewerService.current()).thenReturn(new Viewer(Viewer.Kind.EDITOR, TestCallers.editor()));

        assertThatThrownBy(() -> service.updateAll(List.of(), new ItemsInput(null, null, null, null, "14/2"), false))
                .isInstanceOf(BadRequestException.class);
    }

    @Test
    void runningImmichsJobAgainFollowsItemsThePollGaveUpOn() {
        final Item givenUp = item(1, album(1));
        final Item ready = item(2, album(1));

        givenUp.setImmichAssetId(uuid(201));
        givenUp.setStatus(ItemStatus.FAILED);
        givenUp.setFailure(ItemFailure.NOT_PROCESSED);
        ready.setImmichAssetId(uuid(202));
        when(viewerService.current()).thenReturn(new Viewer(Viewer.Kind.ADMIN, TestCallers.admin()));
        when(repository.findByUuidIn(List.of(givenUp.getUuid(), ready.getUuid()))).thenReturn(List.of(givenUp, ready));

        service.runImmichJob(List.of(givenUp.getUuid(), ready.getUuid()), ItemDtos.ImmichJob.TRANSCODE_VIDEO);

        verify(immichClient).runAssetJob(List.of(uuid(201), uuid(202)), "transcode-video");
        assertThat(givenUp.getStatus()).isEqualTo(ItemStatus.PROCESSING);
        assertThat(givenUp.getFailure()).isNull();
        assertThat(givenUp.getProcessingSince()).isNotNull();
        assertThat(ready.getStatus()).isEqualTo(ItemStatus.READY);
    }
}
