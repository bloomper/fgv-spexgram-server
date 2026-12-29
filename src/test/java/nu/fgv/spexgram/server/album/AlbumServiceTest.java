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
import nu.fgv.spexgram.server.TestClock;
import nu.fgv.spexgram.server.audit.AuditService;
import nu.fgv.spexgram.server.contribution.SuggestionOutcomes;
import nu.fgv.spexgram.server.immich.ImmichClient;
import nu.fgv.spexgram.server.item.ContributionStatus;
import nu.fgv.spexgram.server.item.Item;
import nu.fgv.spexgram.server.item.ItemRepository;
import nu.fgv.spexgram.server.spex.SpexDto;
import nu.fgv.spexgram.server.spex.SpexService;
import nu.fgv.spexgram.server.util.error.BadRequestException;
import nu.fgv.spexgram.server.util.error.WiderAudienceException;
import nu.fgv.spexgram.server.visibility.Viewer;
import nu.fgv.spexgram.server.visibility.ViewerService;
import nu.fgv.spexgram.server.visibility.Visibility;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentMatchers;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.domain.Sort;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.security.access.AccessDeniedException;

import java.time.Instant;
import java.time.LocalDate;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static nu.fgv.spexgram.server.util.TestUuids.uuid;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Memories of spex whose premiere is near today's date, the places of albums, as the explore page shows them, and
 * publishing unpublished albums in bulk after an import.
 *
 * @author Anders Jacobsson
 * @since 1.0
 */
@ExtendWith(MockitoExtension.class)
class AlbumServiceTest {

    private static final Viewer MEMBER = new Viewer(Viewer.Kind.USER, TestCallers.viewer());
    private static final Viewer EDITOR = new Viewer(Viewer.Kind.EDITOR, TestCallers.editor());

    @Mock
    private AlbumRepository repository;
    @Mock
    private ItemRepository itemRepository;
    @Mock
    private AlbumKindService kindService;
    @Mock
    private SpexService spexService;
    @Mock
    private ViewerService viewerService;
    @Mock
    private AuditService auditService;
    @Mock
    private ImmichClient immichClient;
    @Mock
    private SuggestionOutcomes suggestions;

    private AlbumService service;

    private static Album album(final long id, final String title, final String place, final LocalDate... premieres) {
        final Album album = new Album();
        final AlbumKind kind = new AlbumKind();

        kind.setUuid(uuid(900));
        kind.setNameSv("Föreställning");
        kind.setNameEn("Show");
        album.setId(id);
        album.setUuid(uuid((int) id));
        album.setTitle(title);
        album.setKind(kind);
        album.setPlace(place);
        album.setVisibility(Visibility.MEMBERS);
        for (final LocalDate premiere : premieres) {
            final SpexRef ref = new SpexRef();

            ref.setId(uuid(500 + (int) id));
            ref.setTitle(title);
            ref.setYear(premiere.getYear());
            ref.setPremiere(premiere);
            album.getSpex().add(ref);
        }
        return album;
    }

    private static <T> Specification<T> anySpec() {
        return ArgumentMatchers.any();
    }

    @BeforeEach
    void setUp() {
        service = new AlbumService(repository, itemRepository, kindService, spexService, viewerService, auditService,
                immichClient, suggestions, new TestClock(Instant.parse("2026-11-17T10:00:00Z")));
        lenient().when(viewerService.current()).thenReturn(MEMBER);
    }

    @Test
    void aPremiereIsNearTodayAcrossTheTurnOfTheYearAndOnTheTwentyNinthOfFebruary() {
        assertThat(AlbumService.daysFromPremiere(LocalDate.of(1984, 1, 2), LocalDate.of(2026, 12, 30))).isEqualTo(3);
        assertThat(AlbumService.daysFromPremiere(LocalDate.of(1984, 11, 20), LocalDate.of(2026, 11, 17))).isEqualTo(3);
        assertThat(AlbumService.daysFromPremiere(LocalDate.of(1984, 2, 29), LocalDate.of(2027, 2, 28))).isZero();
    }

    @Test
    void albumsOfSpexWhosePremiereIsNearTodayInEarlierYearsAreRememberedNearestFirst() {
        final Album near = album(1, "Nobel", "Kårhuset", LocalDate.of(1975, 11, 17));
        final Album nearer = album(2, "Cleopatra", "Kårhuset", LocalDate.of(1990, 11, 19));
        final Album nearAndNewer = album(3, "Charles", "Kårhuset", LocalDate.of(2001, 11, 15));
        final Album far = album(4, "Fiesco", "Kårhuset", LocalDate.of(1980, 3, 1));
        final Album thisYear = album(5, "Anno 2026", "Kårhuset", LocalDate.of(2026, 11, 17));
        final Album none = album(6, "Jubileum", "Kårhuset");

        when(repository.findAll(AlbumServiceTest.<Album>anySpec())).thenReturn(List.of(near, nearer, nearAndNewer, far, thisYear, none));

        // Two days off either way: the newer spex first
        assertThat(service.premiereAlbums(7, 12)).extracting(AlbumDtos.AlbumDto::title)
                .containsExactly("Nobel", "Charles", "Cleopatra");
        assertThat(service.premiereAlbums(0, 12)).extracting(AlbumDtos.AlbumDto::title).containsExactly("Nobel");
        assertThat(service.premiereAlbums(7, 1)).extracting(AlbumDtos.AlbumDto::title).containsExactly("Nobel");
    }

    @Test
    void placesThatDifferOnlyInCaseAreOnePlaceMostFirst() {
        when(repository.findAll(AlbumServiceTest.<Album>anySpec())).thenReturn(List.of(
                album(1, "A", "Kårhuset"), album(2, "B", "kårhuset "), album(3, "C", "Kårhuset"),
                album(4, "D", "Lisebergshallen"), album(5, "E", " ")));

        assertThat(service.places()).containsExactly(new AlbumDtos.PlaceDto("Kårhuset", 3), new AlbumDtos.PlaceDto("Lisebergshallen", 1));
    }

    private static Album unpublished(final long id, final String title) {
        final Album album = album(id, title, "Kårhuset");

        album.setVisibility(Visibility.UNPUBLISHED);
        return album;
    }

    private static Item item(final long id, final Visibility visibility, final @Nullable ContributionStatus contribution) {
        final Item item = new Item();

        item.setId(id);
        item.setVisibility(visibility);
        item.setContributionStatus(contribution);
        return item;
    }

    @Test
    void publishingAnAlbumPublishesItsUnpublishedItemsButLeavesContributionsReportedAndPublishedItemsAsTheyAre() {
        final Album album = unpublished(1, "Föreställningsbilder");
        final Item imported = item(11, Visibility.UNPUBLISHED, null);
        final Item waiting = item(12, Visibility.UNPUBLISHED, ContributionStatus.WAITING);
        final Item reported = item(13, Visibility.UNPUBLISHED, null);
        final Item members = item(14, Visibility.MEMBERS, null);

        when(viewerService.current()).thenReturn(EDITOR);
        when(repository.findByUuid(album.getUuid())).thenReturn(Optional.of(album));
        when(itemRepository.findByAlbumAndTrashedAtIsNull(album)).thenReturn(List.of(imported, waiting, reported, members));
        when(itemRepository.findHiddenByOpenReports(anyCollection())).thenReturn(Set.of(13L));

        assertThat(service.publish(List.of(album.getUuid(), album.getUuid()), Visibility.PUBLIC))
                .isEqualTo(new AlbumDtos.AlbumsPublishResult(1, 1));
        assertThat(album.getVisibility()).isEqualTo(Visibility.PUBLIC);
        assertThat(imported.getVisibility()).isEqualTo(Visibility.PUBLIC);
        assertThat(waiting.getVisibility()).isEqualTo(Visibility.UNPUBLISHED);
        assertThat(reported.getVisibility()).isEqualTo(Visibility.UNPUBLISHED);
        assertThat(members.getVisibility()).isEqualTo(Visibility.MEMBERS);
        verify(auditService).record(eq("VISIBILITY"), eq("ALBUM"), eq(album.getUuid()), any());
    }

    @Test
    void albumsAlreadyPublishedTrashedOrSuggestedAreLeftAsTheyAre() {
        final Album published = album(1, "Publicerat", "Kårhuset");
        final Album trashed = unpublished(2, "Kastat");
        final Album suggested = unpublished(3, "Kräftskivan");
        final Album waiting = unpublished(4, "Rephelg");

        trashed.setTrashedAt(Instant.parse("2026-11-01T10:00:00Z"));
        suggested.setSuggestedBy("medlem");
        when(viewerService.current()).thenReturn(EDITOR);
        for (final Album album : List.of(published, trashed, suggested)) {
            when(repository.findByUuid(album.getUuid())).thenReturn(Optional.of(album));
        }
        when(repository.findByVisibilityAndTrashedAtIsNullAndSuggestedByIsNullAndParticipantsOnlyFalse(eq(Visibility.UNPUBLISHED), any(Sort.class)))
                .thenReturn(List.of(waiting));

        assertThat(service.publish(List.of(published.getUuid(), trashed.getUuid(), suggested.getUuid()), Visibility.MEMBERS))
                .isEqualTo(new AlbumDtos.AlbumsPublishResult(0, 0));
        assertThat(trashed.getVisibility()).isEqualTo(Visibility.UNPUBLISHED);
        assertThat(suggested.getVisibility()).isEqualTo(Visibility.UNPUBLISHED);
        assertThat(suggested.getSuggestedBy()).isEqualTo("medlem");
        verify(auditService, never()).record(anyString(), anyString(), any(UUID.class), any());

        // Without ids, every album waiting to be published
        assertThat(service.publish(null, Visibility.MEMBERS)).isEqualTo(new AlbumDtos.AlbumsPublishResult(1, 0));
        assertThat(waiting.getVisibility()).isEqualTo(Visibility.MEMBERS);
        verify(auditService, times(1)).record(anyString(), anyString(), any(UUID.class), any());
    }

    @Test
    void publishingAnAlbumFromItsPageOrInBulkAcceptsTheSuggestionOfItButUnpublishingDoesNot() {
        final Album suggested = unpublished(1, "Kräftskivan");
        final Album waiting = unpublished(2, "Rephelg");

        suggested.setSuggestedBy("medlem");
        when(viewerService.current()).thenReturn(EDITOR);
        when(repository.findByUuid(suggested.getUuid())).thenReturn(Optional.of(suggested));
        when(repository.findByUuid(waiting.getUuid())).thenReturn(Optional.of(waiting));

        service.setVisibility(suggested.getUuid(), Visibility.UNPUBLISHED, false, false);
        verify(suggestions, never()).published(any(), any());
        assertThat(suggested.getSuggestedBy()).isEqualTo("medlem");

        service.setVisibility(suggested.getUuid(), Visibility.PUBLIC, false, false);
        verify(suggestions).published(suggested, TestCallers.editor());
        service.publish(List.of(waiting.getUuid()), Visibility.MEMBERS);
        verify(suggestions).published(waiting, TestCallers.editor());
    }

    @Test
    void anAlbumForParticipantsStaysSoWhileUnpublishedAndIsPublishedForMorePeopleOnlyWhenConfirmed() {
        final Album party = album(1, "Fest", "Kårhuset", LocalDate.of(1990, 11, 19));
        final Item open = item(11, Visibility.PUBLIC, null);
        final Item members = item(12, Visibility.MEMBERS, null);

        party.setVisibility(Visibility.PARTICIPANTS);
        when(viewerService.current()).thenReturn(EDITOR);
        when(repository.findByUuid(party.getUuid())).thenReturn(Optional.of(party));
        when(itemRepository.findByAlbum(party)).thenReturn(List.of(open, members));

        service.setVisibility(party.getUuid(), Visibility.UNPUBLISHED, false, false);
        assertThat(party.isParticipantsOnly()).isTrue();
        // Not even by id
        assertThat(service.publish(List.of(party.getUuid()), Visibility.MEMBERS).albums()).isZero();
        for (final Visibility wider : List.of(Visibility.MEMBERS, Visibility.PUBLIC)) {
            assertThatThrownBy(() -> service.setVisibility(party.getUuid(), wider, true, false))
                    .isInstanceOf(WiderAudienceException.class).hasMessageContaining("error.album.wider.publish." + wider);
        }
        assertThat(party.getVisibility()).isEqualTo(Visibility.UNPUBLISHED);

        service.setVisibility(party.getUuid(), Visibility.PARTICIPANTS, false, false);
        assertThat(party.isParticipantsOnly()).isFalse();
        assertThat(open.getVisibility()).isEqualTo(Visibility.PUBLIC);

        // For members: the item marked public, which no visitor has seen, does not reach them now
        service.setVisibility(party.getUuid(), Visibility.MEMBERS, false, true);
        assertThat(party.getVisibility()).isEqualTo(Visibility.MEMBERS);
        assertThat(open.getVisibility()).isEqualTo(Visibility.MEMBERS);
        verify(itemRepository).notPublicAfterOpenReports(List.of(open, members));
    }

    @Test
    void aSpexIsAddedToAnAlbumForParticipantsOnlyWhenConfirmed() {
        final Album party = album(1, "Fest", "Kårhuset", LocalDate.of(1990, 11, 19));
        final UUID own = party.getSpex().getFirst().getId();
        final AlbumDtos.AlbumInput more = new AlbumDtos.AlbumInput(List.of(own, uuid(700)), "Fest", null, null, null, null, null);
        final SpexDto other = mock(SpexDto.class);

        party.setVisibility(Visibility.PARTICIPANTS);
        when(viewerService.current()).thenReturn(EDITOR);
        when(repository.findByUuid(party.getUuid())).thenReturn(Optional.of(party));
        when(spexService.byId(uuid(700))).thenReturn(other);
        doAnswer(call -> {
            call.<SpexRef>getArgument(1).setId(uuid(700));
            return null;
        }).when(spexService).copy(eq(other), any());

        assertThatThrownBy(() -> service.update(party.getUuid(), more, false))
                .isInstanceOf(WiderAudienceException.class).hasMessageContaining("error.album.wider.spex");
        assertThat(party.getSpex()).hasSize(1);
        service.update(party.getUuid(), new AlbumDtos.AlbumInput(List.of(own), "Festen", null, null, null, null, null), false);
        service.update(party.getUuid(), more, true);
        assertThat(party.getSpex()).hasSize(2);
    }

    @Test
    void onlyEditorsPublishInBulkForMembersOrThePublicAndAtMostAThousandAtATime() {
        assertThatThrownBy(() -> service.publish(null, Visibility.MEMBERS)).isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(service::toPublish).isInstanceOf(AccessDeniedException.class);

        when(viewerService.current()).thenReturn(EDITOR);
        assertThatThrownBy(() -> service.publish(null, Visibility.UNPUBLISHED)).isInstanceOf(BadRequestException.class);
        assertThatThrownBy(() -> service.publish(Collections.nCopies(AlbumService.MAX_BULK + 1, uuid(1)), Visibility.MEMBERS))
                .isInstanceOf(BadRequestException.class);
    }

    @Test
    void theAlbumsToPublishTellHowManyItemsArePublishedWithThemAndHowManyWaitForTheirOwnReview() {
        final Album album = unpublished(1, "Föreställningsbilder");

        when(viewerService.current()).thenReturn(EDITOR);
        when(repository.findByVisibilityAndTrashedAtIsNullAndSuggestedByIsNullAndParticipantsOnlyFalse(eq(Visibility.UNPUBLISHED), any(Sort.class)))
                .thenReturn(List.of(album));
        when(itemRepository.findByAlbumAndTrashedAtIsNull(album)).thenReturn(List.of(
                item(11, Visibility.UNPUBLISHED, null), item(12, Visibility.UNPUBLISHED, null),
                item(13, Visibility.UNPUBLISHED, ContributionStatus.WAITING), item(14, Visibility.UNPUBLISHED, null),
                item(15, Visibility.MEMBERS, null)));
        when(itemRepository.findHiddenByOpenReports(anyCollection())).thenReturn(Set.of(14L));

        assertThat(service.toPublish()).singleElement().satisfies(toPublish -> {
            assertThat(toPublish.album().title()).isEqualTo("Föreställningsbilder");
            assertThat(toPublish.items()).isEqualTo(2);
            assertThat(toPublish.held()).isEqualTo(2);
        });
    }
}
