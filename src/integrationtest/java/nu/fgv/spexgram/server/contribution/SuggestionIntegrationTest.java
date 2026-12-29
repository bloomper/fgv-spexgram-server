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

import nu.fgv.spexgram.server.AbstractIntegrationTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.io.ClassPathResource;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Album suggestions (5.4 of the spec): publishing the album in any way accepts the suggestion, and a review never
 * touches a published album nor deletes what is in one.
 *
 * @author Anders Jacobsson
 * @since 1.0
 */
class SuggestionIntegrationTest extends AbstractIntegrationTest {

    private static final String REVIEW = "mutation($id: ID!, $accept: Boolean!) { albumSuggestionReview(id: $id, accept: $accept) { status } }";
    private static final String STATUS = "SELECT status FROM album_suggestion WHERE uuid = :id";

    @TempDir
    private Path folder;

    private record Suggested(String id, String album) {
    }

    private Suggested suggest(final String title) {
        final var response = graphQl(VIEWER).document("mutation($t: String!) { albumSuggest(input: {title: $t}) { id album { id } } }")
                .variable("t", title).execute();

        return new Suggested(response.path("albumSuggest.id").entity(String.class).get(),
                response.path("albumSuggest.album.id").entity(String.class).get());
    }

    private void setVisibility(final String album, final String visibility) {
        graphQl(EDITOR).document("mutation($id: ID!, $v: Visibility!) { albumSetVisibility(id: $id, visibility: $v) { skipped } }")
                .variables(Map.of("id", album, "v", visibility)).execute().errors().verify();
    }

    private String text(final String sql, final String id) {
        return jdbcClient.sql(sql).param("id", id).query(String.class).single();
    }

    private void expectVisibility(final String album, final String visibility) {
        assertThat(text("SELECT visibility FROM album WHERE uuid = :id AND trashed_at IS NULL", album)).isEqualTo(visibility);
    }

    @Test
    void publishingASuggestedAlbumFromItsPageAcceptsTheSuggestionAndTellsTheSuggester() throws Exception {
        final Suggested suggested = suggest("Kräftskivan");
        final List<String> items = readyPhotos(suggested.album(), folder, "Hattarna");

        setVisibility(suggested.album(), "PUBLIC");

        graphQl(VIEWER).document("{ albumSuggestions { id status handledAt album { id } } }").execute()
                .path("albumSuggestions[0].status").entity(String.class).isEqualTo("ACCEPTED")
                .path("albumSuggestions[0].handledAt").hasValue()
                .path("albumSuggestions[0].album.id").entity(String.class).isEqualTo(suggested.album());
        assertThat(MAIL.getReceivedMessages()).hasSize(1);
        assertThat(MAIL.getReceivedMessages()[0].getAllRecipients()[0]).hasToString(VIEWER);
        expectError(graphQl(EDITOR).document(REVIEW).variables(Map.of("id", suggested.id(), "accept", false)).execute(), "NOT_FOUND");
        expectVisibility(suggested.album(), "PUBLIC");
        assertThat(jdbcClient.sql("SELECT COUNT(*) FROM item").query(Integer.class).single()).isEqualTo(items.size());
    }

    @Test
    void aSuggestionLeftOpenByAnAlreadyPublishedAlbumIsNotReviewedAndTheMigrationAcceptsIt() throws Exception {
        final Suggested suggested = suggest("Kräftskivan");
        final Suggested waiting = suggest("Sittningen");

        // As publishing it from its page left it before
        jdbcClient.sql("UPDATE album SET visibility = 'PUBLIC', suggested_by = NULL WHERE uuid = :id").param("id", suggested.album()).update();
        for (final boolean accept : List.of(true, false)) {
            expectError(graphQl(EDITOR).document(REVIEW).variables(Map.of("id", suggested.id(), "accept", accept)).execute(), "BAD_REQUEST");
        }
        expectVisibility(suggested.album(), "PUBLIC");

        jdbcClient.sql(new ClassPathResource("db/migration/V1_12__close_published_suggestions.sql").getContentAsString(StandardCharsets.UTF_8)
                .replaceAll("(?m)^--.*$", "").strip().replaceAll(";$", "")).update();

        assertThat(text(STATUS, suggested.id())).isEqualTo("ACCEPTED");
        assertThat(jdbcClient.sql("SELECT COUNT(*) FROM album_suggestion WHERE handled_at IS NOT NULL").query(Integer.class).single()).isEqualTo(1);
        assertThat(text(STATUS, waiting.id())).isEqualTo("OPEN");
    }

    @Test
    void bulkPublishingLeavesASuggestionToItsReviewAndAcceptsOneWhoseAlbumWaitsToBePublished() {
        final Suggested suggested = suggest("Kräftskivan");
        final Suggested unpublishedAgain = suggest("Sittningen");

        jdbcClient.sql("UPDATE album SET suggested_by = NULL WHERE uuid = :id").param("id", unpublishedAgain.album()).update();
        graphQl(EDITOR).document("mutation { albumsPublish { albums } }").execute()
                .path("albumsPublish.albums").entity(Integer.class).isEqualTo(1);

        assertThat(text(STATUS, suggested.id())).isEqualTo("OPEN");
        assertThat(text(STATUS, unpublishedAgain.id())).isEqualTo("ACCEPTED");
    }

    @Test
    void rejectingPutsTheAlbumInTheTrashWithWhatOthersAddedAndRestoringItGivesAnOrdinaryAlbum() throws Exception {
        final Suggested suggested = suggest("Kräftskivan");
        final List<String> items = readyPhotos(suggested.album(), folder, "Redaktörens bild");
        final String contribution = graphQl(VIEWER)
                .document("mutation($album: ID!, $uploads: [String!]!) { contributionsAdd(albumId: $album, uploadIds: $uploads) { item { id } } }")
                .variables(Map.of("album", suggested.album(), "uploads", List.of(upload(VIEWER, photo(folder, "mitt-foto.jpg")))))
                .execute()
                .path("contributionsAdd[0].item.id").entity(String.class).get();

        expectError(graphQl(VIEWER).document(REVIEW).variables(Map.of("id", suggested.id(), "accept", false)).execute(), "FORBIDDEN");
        graphQl(EDITOR).document(REVIEW).variables(Map.of("id", suggested.id(), "accept", false)).execute()
                .path("albumSuggestionReview.status").entity(String.class).isEqualTo("REJECTED");

        graphQl(EDITOR).document("{ trash { albums { id } } contributions { id } }").execute()
                .path("trash.albums[*].id").entityList(String.class).containsExactly(suggested.album())
                .path("contributions").entityList(Object.class).hasSize(0);
        graphQl(VIEWER).document("query($id: ID!) { album(id: $id) { id } myContributions { id } }").variable("id", suggested.album()).execute()
                .path("album").valueIsNull()
                .path("myContributions").entityList(Object.class).hasSize(0);
        assertThat(immichClient.asset(java.util.UUID.fromString(text("SELECT immich_asset_id FROM item WHERE uuid = :id", items.getFirst())))).isPresent();

        graphQl(EDITOR).document("mutation($id: ID!) { albumRestore(id: $id) { suggested visibility itemCount } }").variable("id", suggested.album()).execute()
                .path("albumRestore.suggested").entity(Boolean.class).isEqualTo(false)
                .path("albumRestore.visibility").entity(String.class).isEqualTo("UNPUBLISHED")
                .path("albumRestore.itemCount").entity(Integer.class).isEqualTo(2);
        graphQl(EDITOR).document("{ contributions { id } }").execute()
                .path("contributions[*].id").entityList(String.class).containsExactly(contribution);
    }
}
