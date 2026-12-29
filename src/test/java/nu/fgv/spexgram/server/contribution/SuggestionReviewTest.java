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

package nu.fgv.spexgram.server.contribution;

import nu.fgv.spexgram.server.TestCallers;
import nu.fgv.spexgram.server.TestClock;
import nu.fgv.spexgram.server.album.Album;
import nu.fgv.spexgram.server.album.AlbumKindService;
import nu.fgv.spexgram.server.album.AlbumRepository;
import nu.fgv.spexgram.server.album.AlbumService;
import nu.fgv.spexgram.server.audit.AuditService;
import nu.fgv.spexgram.server.item.ItemIntake;
import nu.fgv.spexgram.server.item.ItemRepository;
import nu.fgv.spexgram.server.item.ItemService;
import nu.fgv.spexgram.server.item.ItemViews;
import nu.fgv.spexgram.server.mail.Mailer;
import nu.fgv.spexgram.server.user.UserDirectory;
import nu.fgv.spexgram.server.util.error.BadRequestException;
import nu.fgv.spexgram.server.visibility.Viewer;
import nu.fgv.spexgram.server.visibility.ViewerService;
import nu.fgv.spexgram.server.visibility.Visibility;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Optional;

import static nu.fgv.spexgram.server.util.TestUuids.uuid;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Editors' reviews of album suggestions: only of an album still unpublished and suggested, never deleting anything, and
 * closed when the album is published in another way.
 *
 * @author Anders Jacobsson
 * @since 1.0
 */
@ExtendWith(MockitoExtension.class)
class SuggestionReviewTest {

    private static final Instant NOW = Instant.parse("2026-12-29T10:00:00Z");
    private static final String SUGGESTER = "medlem";

    @Mock
    private ItemRepository itemRepository;
    @Mock
    private AlbumRepository albumRepository;
    @Mock
    private ContributionReviewRepository reviewRepository;
    @Mock
    private AlbumSuggestionRepository suggestionRepository;
    @Mock
    private ContributionQuota quota;
    @Mock
    private ItemIntake intake;
    @Mock
    private ItemService itemService;
    @Mock
    private ItemViews views;
    @Mock
    private AlbumService albumService;
    @Mock
    private AlbumKindService kindService;
    @Mock
    private ViewerService viewerService;
    @Mock
    private AuditService auditService;
    @Mock
    private UserDirectory directory;
    @Mock
    private Mailer mailer;
    @Mock
    private TransactionTemplate transactionTemplate;

    private SuggestionOutcomes outcomes;
    private ContributionService service;
    private Album album;
    private AlbumSuggestion suggestion;

    @BeforeEach
    void setUp() {
        final TestClock clock = new TestClock(NOW);

        outcomes = new SuggestionOutcomes(suggestionRepository, directory, mailer, auditService, clock);
        service = new ContributionService(itemRepository, albumRepository, reviewRepository, suggestionRepository, outcomes, quota,
                intake, itemService, views, albumService, kindService, viewerService, auditService, directory, mailer,
                transactionTemplate, clock);
        album = new Album();
        album.setId(1L);
        album.setUuid(uuid(1));
        album.setTitle("Kräftskivan");
        album.setVisibility(Visibility.UNPUBLISHED);
        album.setSuggestedBy(SUGGESTER);
        suggestion = new AlbumSuggestion();
        suggestion.setAlbum(album);
        suggestion.setTitle(album.getTitle());
        suggestion.setSuggestedBySubject(SUGGESTER);
        suggestion.setCreatedAt(NOW);
        lenient().when(viewerService.current()).thenReturn(new Viewer(Viewer.Kind.EDITOR, TestCallers.editor()));
        lenient().when(suggestionRepository.findByUuid(suggestion.getUuid())).thenReturn(Optional.of(suggestion));
        lenient().when(directory.user(SUGGESTER)).thenReturn(Optional.of(new UserDirectory.Recipient("medlem@spexgram.test", "Lisa Test", Locale.of("sv"))));
    }

    @Test
    void rejectingPutsTheAlbumInTheTrashWithItsItemsAndDeletesNothing() {
        assertThat(service.reviewSuggestion(suggestion.getUuid(), false, "Finns redan").status()).isEqualTo(AlbumSuggestion.Status.REJECTED);

        verify(albumService).trash(album.getUuid());
        verify(albumService, never()).deleteWithItems(any(), anyBoolean());
        // Restored from the trash it is an ordinary unpublished album
        assertThat(album.getSuggestedBy()).isNull();
        assertThat(suggestion.getMessage()).isEqualTo("Finns redan");
        assertThat(suggestion.getHandledAt()).isEqualTo(NOW);
        verify(mailer).send(eq("medlem@spexgram.test"), any(), anyList());
    }

    @Test
    void acceptingPublishesTheAlbumForMembers() {
        assertThat(service.reviewSuggestion(suggestion.getUuid(), true, null).status()).isEqualTo(AlbumSuggestion.Status.ACCEPTED);
        assertThat(album.getVisibility()).isEqualTo(Visibility.MEMBERS);
        assertThat(album.getSuggestedBy()).isNull();
    }

    @Test
    void anAlbumPublishedOrNoLongerSuggestedIsNeitherRejectedNorAccepted() {
        album.setVisibility(Visibility.PARTICIPANTS);
        refused("error.suggestion.published");

        album.setVisibility(Visibility.UNPUBLISHED);
        album.setSuggestedBy(null);
        refused("error.suggestion.published");
        assertThat(suggestion.getStatus()).isEqualTo(AlbumSuggestion.Status.OPEN);
        verify(albumService, never()).trash(any());
        verify(mailer, never()).send(any(), any(), anyList());
    }

    private void refused(final String code) {
        for (final boolean accept : List.of(true, false)) {
            assertThatThrownBy(() -> service.reviewSuggestion(suggestion.getUuid(), accept, null))
                    .isInstanceOf(BadRequestException.class).hasMessageContaining(code);
        }
    }

    @Test
    void anAlbumWithPhotosForParticipantsIsPublishedFromItsOwnPage() {
        album.setParticipantsOnly(true);
        assertThatThrownBy(() -> service.reviewSuggestion(suggestion.getUuid(), true, null))
                .hasMessageContaining("error.suggestion.forParticipants");
        assertThat(album.getVisibility()).isEqualTo(Visibility.UNPUBLISHED);
    }

    @Test
    void anAlbumInTheTrashOrDeletedCanOnlyBeRejected() {
        album.setTrashedAt(NOW);
        assertThatThrownBy(() -> service.reviewSuggestion(suggestion.getUuid(), true, null)).hasMessageContaining("error.album.trashed");
        suggestion.setAlbum(null);
        assertThatThrownBy(() -> service.reviewSuggestion(suggestion.getUuid(), true, null)).hasMessageContaining("error.suggestion.albumGone");

        assertThat(service.reviewSuggestion(suggestion.getUuid(), false, null).status()).isEqualTo(AlbumSuggestion.Status.REJECTED);
    }

    @Test
    void publishingTheAlbumInAnotherWayAcceptsTheSuggestionAndTellsTheSuggester() {
        when(suggestionRepository.findByAlbumAndStatus(album, AlbumSuggestion.Status.OPEN)).thenReturn(List.of(suggestion));

        outcomes.published(album, TestCallers.editor());

        assertThat(album.getSuggestedBy()).isNull();
        assertThat(suggestion.getStatus()).isEqualTo(AlbumSuggestion.Status.ACCEPTED);
        assertThat(suggestion.getHandledBy()).isEqualTo(TestCallers.editor().subject());
        assertThat(suggestion.getHandledAt()).isEqualTo(NOW);
        verify(auditService).record(eq("REVIEW"), eq("ALBUM"), eq(album.getUuid()), any());
        verify(mailer).text("mail.suggestion.accepted", Locale.of("sv"), "Kräftskivan");
        verify(mailer).send(eq("medlem@spexgram.test"), any(), anyList());
    }

    @Test
    void onlyEditorsReview() {
        when(viewerService.current()).thenReturn(new Viewer(Viewer.Kind.USER, TestCallers.viewer()));
        assertThatThrownBy(() -> service.reviewSuggestion(suggestion.getUuid(), false, null)).isInstanceOf(AccessDeniedException.class);
    }
}
