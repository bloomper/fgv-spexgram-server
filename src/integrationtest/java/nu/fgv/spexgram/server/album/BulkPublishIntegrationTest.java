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

import nu.fgv.spexgram.server.AbstractIntegrationTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Publishing many unpublished albums at once, after an import (5.2 of the spec): each with its unpublished items, as
 * publishing it on its own does, leaving contributions and reported items to their own review.
 *
 * @author Anders Jacobsson
 * @since 1.0
 */
class BulkPublishIntegrationTest extends AbstractIntegrationTest {

    private static final String PUBLISH = "mutation($ids: [ID!], $v: Visibility) { albumsPublish(ids: $ids, visibility: $v) { albums items } }";

    @TempDir
    private Path folder;

    private String visibility(final String itemId) {
        return jdbcClient.sql("SELECT visibility FROM item WHERE uuid = :id").param("id", itemId).query(String.class).single();
    }

    private int audited() {
        return jdbcClient.sql("SELECT COUNT(*) FROM audit_entry WHERE action = 'VISIBILITY' AND entity_type = 'ALBUM'")
                .query(Integer.class).single();
    }

    @Test
    void editorsPublishTheUnpublishedAlbumsGivenOrAllWithTheirUnpublishedItemsButNotWhatWaitsForReview() throws Exception {
        final String album = createAlbum("MEMBERS");
        final List<String> items = readyPhotos(album, folder, "Importerad", "Anmäld", "Medlemsbild");
        final String imported = items.get(0);
        final String reported = items.get(1);
        final String members = items.get(2);

        // As an import leaves it: an unpublished item
        graphQl(EDITOR).document("mutation($ids: [ID!]!) { itemsUpdate(ids: $ids, input: {visibility: UNPUBLISHED}) { skipped } }")
                .variable("ids", List.of(imported)).execute().errors().verify();
        // A member is in a photo, which a report hides until it is handled, and contributes one that waits for review
        graphQl(VIEWER).document("mutation($id: ID!) { reportCreate(input: {itemId: $id, reason: I_AM_IN_IT}) { id } }")
                .variable("id", reported).execute().errors().verify();
        final String contribution = graphQl(VIEWER)
                .document("mutation($album: ID!, $uploads: [String!]!) { contributionsAdd(albumId: $album, uploadIds: $uploads) { item { id } } }")
                .variables(Map.of("album", album, "uploads", List.of(upload(VIEWER, photo(folder, "mitt-foto.jpg")))))
                .execute()
                .path("contributionsAdd[0].item.id").entity(String.class).get();

        graphQl(EDITOR).document("mutation($id: ID!) { albumSetVisibility(id: $id, visibility: UNPUBLISHED) { skipped } }")
                .variable("id", album).execute().errors().verify();

        final String empty = createAlbum("UNPUBLISHED");
        final String suggested = graphQl(VIEWER).document("mutation { albumSuggest(input: {title: \"Kräftskivan\"}) { album { id } } }")
                .execute().path("albumSuggest.album.id").entity(String.class).get();
        final String trashed = createAlbum("UNPUBLISHED");

        graphQl(EDITOR).document("mutation($id: ID!) { albumTrash(id: $id) { id } }").variable("id", trashed).execute().errors().verify();

        expectError(graphQl(VIEWER).document("{ albumsToPublish { held } }").execute(), "FORBIDDEN");
        expectError(graphQl(VIEWER).document(PUBLISH).execute(), "FORBIDDEN");
        expectError(graphQl(EDITOR).document(PUBLISH).variable("v", "UNPUBLISHED").execute(), "BAD_REQUEST");

        // Suggestions and trashed albums are not listed; the album tells what waits for its own review
        graphQl(EDITOR).document("{ albumsToPublish { album { id } items held } }").execute()
                .path("albumsToPublish[*].album.id").entityList(String.class).hasSize(2).contains(album, empty)
                .path("albumsToPublish[?(@.album.id == '" + album + "')].items").entityList(Integer.class).containsExactly(1)
                .path("albumsToPublish[?(@.album.id == '" + album + "')].held").entityList(Integer.class).containsExactly(2);

        final int before = audited();

        graphQl(EDITOR).document(PUBLISH).variables(Map.of("ids", List.of(album, suggested), "v", "PUBLIC")).execute()
                .path("albumsPublish.albums").entity(Integer.class).isEqualTo(1)
                .path("albumsPublish.items").entity(Integer.class).isEqualTo(1);
        assertThat(visibility(imported)).isEqualTo("PUBLIC");
        assertThat(visibility(reported)).isEqualTo("UNPUBLISHED");
        assertThat(visibility(members)).isEqualTo("MEMBERS");
        assertThat(visibility(contribution)).isEqualTo("UNPUBLISHED");
        graphQl(null).document("query($id: ID!) { album(id: $id) { visibility } }").variable("id", album).execute()
                .path("album.visibility").entity(String.class).isEqualTo("PUBLIC");
        graphQl(EDITOR).document("{ contributions { id } }").execute()
                .path("contributions[*].id").entityList(String.class).containsExactly(contribution);

        // Without ids, every album still waiting; for members by default
        graphQl(EDITOR).document(PUBLISH).execute()
                .path("albumsPublish.albums").entity(Integer.class).isEqualTo(1)
                .path("albumsPublish.items").entity(Integer.class).isEqualTo(0);
        graphQl(EDITOR).document(PUBLISH).execute().path("albumsPublish.albums").entity(Integer.class).isEqualTo(0);
        graphQl(VIEWER).document("query($id: ID!) { album(id: $id) { visibility } }").variable("id", empty).execute()
                .path("album.visibility").entity(String.class).isEqualTo("MEMBERS");
        graphQl(EDITOR).document("query($id: ID!) { album(id: $id) { visibility suggested } }").variable("id", suggested).execute()
                .path("album.visibility").entity(String.class).isEqualTo("UNPUBLISHED")
                .path("album.suggested").entity(Boolean.class).isEqualTo(true);
        // Each album is in the audit log, as albumSetVisibility records it
        assertThat(audited()).isEqualTo(before + 2);
    }
}
