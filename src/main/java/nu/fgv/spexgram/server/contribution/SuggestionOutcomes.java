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

import lombok.extern.slf4j.Slf4j;
import nu.fgv.spexgram.server.album.Album;
import nu.fgv.spexgram.server.audit.AuditService;
import nu.fgv.spexgram.server.mail.Mailer;
import nu.fgv.spexgram.server.user.Caller;
import nu.fgv.spexgram.server.user.UserDirectory;
import nu.fgv.spexgram.server.util.StoredText;
import nu.fgv.spexgram.server.util.error.DirectoryUnavailableException;
import org.jspecify.annotations.Nullable;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.util.ArrayList;
import java.util.List;

/**
 * Closes album suggestions and tells the suggesters by email, whether an editor reviews the suggestion or publishes its
 * album in another way, which accepts it.
 *
 * @author Anders Jacobsson
 * @since 1.0
 */
@Slf4j
@Component
public class SuggestionOutcomes {

    private final AlbumSuggestionRepository repository;
    private final UserDirectory directory;
    private final Mailer mailer;
    private final AuditService auditService;
    private final Clock clock;

    public SuggestionOutcomes(final AlbumSuggestionRepository repository, final UserDirectory directory, final Mailer mailer,
                              final AuditService auditService, final Clock clock) {
        this.repository = repository;
        this.directory = directory;
        this.mailer = mailer;
        this.auditService = auditService;
        this.clock = clock;
    }

    /**
     * The album is published, so it is no longer a suggestion: an open suggestion of it is accepted, and the suggester
     * told.
     */
    public void published(final Album album, final Caller editor) {
        album.setSuggestedBy(null);
        repository.findByAlbumAndStatus(album, AlbumSuggestion.Status.OPEN).forEach(suggestion -> {
            auditService.record("REVIEW", "ALBUM", album.getUuid(), StoredText.of("audit.album.acceptProposal", album.getTitle()));
            close(suggestion, AlbumSuggestion.Status.ACCEPTED, null, editor);
        });
    }

    /**
     * Closes the suggestion and tells the suggester.
     */
    void close(final AlbumSuggestion suggestion, final AlbumSuggestion.Status status, final @Nullable String message, final Caller editor) {
        suggestion.setStatus(status);
        suggestion.setMessage(message);
        suggestion.setHandledBy(editor.subject());
        suggestion.setHandledAt(clock.instant());
        tellSuggester(suggestion);
    }

    private void tellSuggester(final AlbumSuggestion suggestion) {
        try {
            directory.user(suggestion.getSuggestedBySubject()).ifPresent(recipient -> {
                final List<String> lines = new ArrayList<>();
                final boolean accepted = suggestion.getStatus() == AlbumSuggestion.Status.ACCEPTED;

                lines.add(mailer.text(accepted ? "mail.suggestion.accepted" : "mail.suggestion.rejected", recipient.locale(), suggestion.getTitle()));
                if (suggestion.getMessage() != null) {
                    lines.add("");
                    lines.add(suggestion.getMessage());
                }
                if (accepted && suggestion.getAlbum() != null) {
                    lines.add("");
                    lines.add(mailer.link("/albums/" + suggestion.getAlbum().getUuid()));
                }
                mailer.send(recipient.email(), mailer.text("mail.suggestion.subject", recipient.locale(), suggestion.getTitle()), lines);
            });
        } catch (final DirectoryUnavailableException e) {
            log.warn("Could not read the suggester's address in Keycloak, so they are not told of the review of suggestion {}", suggestion.getUuid());
        }
    }
}
