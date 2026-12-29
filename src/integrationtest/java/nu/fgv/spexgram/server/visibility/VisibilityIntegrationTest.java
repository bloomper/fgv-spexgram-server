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


package nu.fgv.spexgram.server.visibility;

import nu.fgv.spexgram.server.AbstractIntegrationTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.containing;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Who sees what (4.1 and 5.10 of the spec): visitors only public albums and items, a public item in an album for
 * members by its address but not the album, members more, editors everything.
 *
 * @author Anders Jacobsson
 * @since 1.0
 */
class VisibilityIntegrationTest extends AbstractIntegrationTest {

    private static final String MEDIA = "^https://media\\.spexgram\\.test/a/[0-9a-f-]{36}/%s/\\d+/[A-Za-z0-9_-]{22}$";

    @TempDir
    private Path folder;

    private void setItemVisibility(final String itemId, final String visibility) {
        graphQl(EDITOR)
                .document("mutation($ids: [ID!]!, $v: Visibility) { itemsUpdate(ids: $ids, input: {visibility: $v}) { items { visibility } } }")
                .variables(Map.of("ids", List.of(itemId), "v", visibility))
                .execute()
                .errors().verify();
    }

    @Test
    void aVisitorSeesOnlyPublicAlbumsAndTheirPublicItems() throws Exception {
        final String publicAlbum = createAlbum("PUBLIC");
        final String membersAlbum = createAlbum("MEMBERS");
        final List<String> items = readyPhotos(publicAlbum, folder, "Kören på scenen", "Bakom kulisserna");

        readyPhotos(membersAlbum, folder, "Festen efteråt");
        setItemVisibility(items.getFirst(), "PUBLIC");

        graphQl(null)
                .document("{ albums { totalCount albums { id itemCount items { items { id visibility effectiveVisibility } } } } }")
                .execute()
                .path("albums.totalCount").entity(Integer.class).isEqualTo(1)
                .path("albums.albums[0].id").entity(String.class).isEqualTo(publicAlbum)
                .path("albums.albums[0].itemCount").entity(Integer.class).isEqualTo(1)
                .path("albums.albums[0].items.items[*].id").entityList(String.class).containsExactly(items.getFirst());
        graphQl(null).document("query($id: ID!) { album(id: $id) { id } }").variable("id", membersAlbum).execute()
                .path("album").valueIsNull();
        graphQl(null).document("query($id: ID!) { item(id: $id) { id } }").variable("id", items.get(1)).execute()
                .path("item").valueIsNull();
        graphQl(null)
                .document("{ search(q: \"kören\") { albums { id } items { id } } }")
                .execute()
                .path("search.items[*].id").entityList(String.class).containsExactly(items.getFirst());
        graphQl(null)
                .document("{ search(q: \"festen\") { items { id } } }")
                .execute()
                .path("search.items").entityList(Object.class).hasSize(0);
    }

    @Test
    void eachAlbumOfAPageGetsTheCoverTheViewerMaySee() throws Exception {
        final String first = createAlbum("PUBLIC");
        final String second = createAlbum("PUBLIC");
        final List<String> firstItems = readyPhotos(first, folder, "Första", "Andra", "Tredje");
        final List<String> secondItems = readyPhotos(second, folder, "Ensam");

        setItemVisibility(firstItems.get(1), "PUBLIC");
        setItemVisibility(firstItems.get(2), "PUBLIC");
        setItemVisibility(secondItems.getFirst(), "PUBLIC");
        // The chosen cover is for members only, so visitors get the album's first public item instead
        graphQl(EDITOR).document("mutation($id: ID!, $item: ID) { albumSetCover(id: $id, itemId: $item) { id } }")
                .variables(Map.of("id", first, "item", firstItems.getFirst())).execute().errors().verify();

        graphQl(EDITOR)
                .document("query($id: ID!) { album(id: $id) { cover { id } } }")
                .variable("id", first)
                .execute()
                .path("album.cover.id").entity(String.class).isEqualTo(firstItems.getFirst());
        graphQl(null)
                .document("{ albums { albums { id cover { id } } } }")
                .execute()
                // Newest first
                .path("albums.albums[*].cover.id").entityList(String.class).containsExactly(secondItems.getFirst(), firstItems.get(1));
    }

    @Test
    void aPublicItemInAnAlbumForMembersIsReachableByIdButTheAlbumIsNotListed() throws Exception {
        final String album = createAlbum("MEMBERS");
        final List<String> items = readyPhotos(album, folder, "Gruppbild", "Repetition");

        setItemVisibility(items.getFirst(), "PUBLIC");

        graphQl(null)
                .document("query($id: ID!) { item(id: $id) { id album { id } uploadedBy latitude effectiveVisibility media { thumbnailUrl previewUrl originalUrl } } }")
                .variable("id", items.getFirst())
                .execute()
                .path("item.id").entity(String.class).isEqualTo(items.getFirst())
                .path("item.album").valueIsNull()
                .path("item.uploadedBy").valueIsNull()
                .path("item.effectiveVisibility").entity(String.class).isEqualTo("PUBLIC")
                .path("item.media.thumbnailUrl").entity(String.class).matches(url -> url.matches(MEDIA.formatted("thumbnail")))
                .path("item.media.previewUrl").entity(String.class).matches(url -> url.matches(MEDIA.formatted("preview")))
                .path("item.media.originalUrl").valueIsNull();
        graphQl(null).document("{ albums { totalCount } }").execute().path("albums.totalCount").entity(Integer.class).isEqualTo(0);
        graphQl(null).document("query($ids: [ID!]!) { publicItems(ids: $ids) { id } }").variable("ids", items).execute()
                .path("publicItems[*].id").entityList(String.class).containsExactly(items.getFirst());
        graphQl(null).document("query($id: ID!) { spexAlbums(spexId: $id) { id } }").variable("id", SPEX_ID).execute()
                .path("spexAlbums").entityList(Object.class).hasSize(0);
    }

    @Test
    void spexipediaAlsoGetsMembersItemsAndAlbumsOfASpexButNoOriginals() throws Exception {
        final String album = createAlbum("MEMBERS");
        final List<String> items = readyPhotos(album, folder, "Gruppbild", "Repetition");
        final String spexipedia = serviceToken("fgv-spexipedia-service");

        setItemVisibility(items.getFirst(), "PUBLIC");
        graphQlWithToken(spexipedia).document("query($ids: [ID!]!) { publicItems(ids: $ids) { id effectiveVisibility media { thumbnailUrl originalUrl } } }")
                .variable("ids", items).execute()
                .path("publicItems[*].id").entityList(String.class).containsExactly(items.toArray(String[]::new))
                .path("publicItems[1].effectiveVisibility").entity(String.class).isEqualTo("MEMBERS")
                .path("publicItems[1].media.thumbnailUrl").entity(String.class).matches(url -> url.matches(MEDIA.formatted("thumbnail")))
                .path("publicItems[1].media.originalUrl").valueIsNull();
        graphQlWithToken(spexipedia).document("query($id: ID!) { spexAlbums(spexId: $id) { id items { items { id } } } }")
                .variable("id", SPEX_ID).execute()
                .path("spexAlbums[*].id").entityList(String.class).containsExactly(album)
                .path("spexAlbums[0].items.items").entityList(Object.class).hasSize(2);
    }

    @Test
    void membersSeeMembersAlbumsAndEditorsAlsoUnpublishedOnes() throws Exception {
        final String members = createAlbum("MEMBERS");
        final String unpublished = createAlbum("UNPUBLISHED");
        final List<String> items = readyPhotos(members, folder, "Medlemsbild", "Opublicerad bild");

        setItemVisibility(items.get(1), "UNPUBLISHED");

        graphQl(VIEWER)
                .document("query($id: ID!) { albums { totalCount } album(id: $id) { itemCount items { items { id media { originalUrl } } } } }")
                .variable("id", members)
                .execute()
                .path("albums.totalCount").entity(Integer.class).isEqualTo(1)
                .path("album.itemCount").entity(Integer.class).isEqualTo(1)
                .path("album.items.items[0].id").entity(String.class).isEqualTo(items.getFirst())
                .path("album.items.items[0].media.originalUrl").valueIsNull();
        graphQl(VIEWER).document("query($id: ID!) { album(id: $id) { id } }").variable("id", unpublished).execute()
                .path("album").valueIsNull();
        graphQl(NO_ACCESS).document("{ albums { totalCount } }").execute()
                .path("albums.totalCount").entity(Integer.class).isEqualTo(0);
        // Renewing addresses gives what the viewer may see; publicItems only what is public
        graphQl(VIEWER).document("query($ids: [ID!]!) { itemMedia(ids: $ids) { id media { previewUrl expiresAt } } }")
                .variable("ids", items).execute()
                .path("itemMedia[*].id").entityList(String.class).containsExactly(items.getFirst())
                .path("itemMedia[0].media.previewUrl").entity(String.class).matches(url -> url.matches(MEDIA.formatted("preview")));
        graphQl(VIEWER).document("query($ids: [ID!]!) { publicItems(ids: $ids) { id } }").variable("ids", items).execute()
                .path("publicItems").entityList(Object.class).hasSize(0);
        graphQl(EDITOR)
                .document("query($id: ID!) { albums { totalCount } album(id: $id) { itemCount visibilityCounts { visibility count } items { items { media { originalUrl } } } } }")
                .variable("id", members)
                .execute()
                .path("albums.totalCount").entity(Integer.class).isEqualTo(2)
                .path("album.itemCount").entity(Integer.class).isEqualTo(2)
                .path("album.items.items[0].media.originalUrl").entity(String.class).matches(url -> url.matches(MEDIA.formatted("original")));
    }

    @Test
    void anAlbumForParticipantsIsSeenByMembersActiveInItsSpexAndEditorsOnly() throws Exception {
        final String album = createAlbum("PARTICIPANTS");
        final List<String> items = readyPhotos(album, folder, "Cast-fest", "Efterfest");
        final String query = "query($id: ID!, $item: ID!) { albums { totalCount } album(id: $id) { itemCount } item(id: $item) { id effectiveVisibility } }";

        // Marked public, but an album for participants shows nothing to others
        setItemVisibility(items.getFirst(), "PUBLIC");

        graphQl(VIEWER).document(query).variables(Map.of("id", album, "item", items.getFirst())).execute()
                .path("albums.totalCount").entity(Integer.class).isEqualTo(0)
                .path("album").valueIsNull()
                .path("item").valueIsNull();
        graphQl(null).document(query).variables(Map.of("id", album, "item", items.getFirst())).execute()
                .path("album").valueIsNull()
                .path("item").valueIsNull();
        graphQl(null).document("query($ids: [ID!]!) { publicItems(ids: $ids) { id } }").variable("ids", items).execute()
                .path("publicItems").entityList(Object.class).hasSize(0);

        activeIn("00000000-0000-7000-8000-0000000000ff", SPEX_ID);

        graphQl(VIEWER).document(query).variables(Map.of("id", album, "item", items.getFirst())).execute()
                .path("albums.totalCount").entity(Integer.class).isEqualTo(1)
                .path("album.itemCount").entity(Integer.class).isEqualTo(2)
                .path("item.effectiveVisibility").entity(String.class).isEqualTo("PARTICIPANTS");
        graphQl(VIEWER).document("{ search(q: \"efterfest\") { items { id } } }").execute()
                .path("search.items[*].id").entityList(String.class).containsExactly(items.get(1));
        // Visitors are never asked about
        graphQl(null).document(query).variables(Map.of("id", album, "item", items.getFirst())).execute()
                .path("albums.totalCount").entity(Integer.class).isEqualTo(0)
                .path("item").valueIsNull();

        activeIn("00000000-0000-7000-8000-0000000000ff");

        graphQl(VIEWER).document(query).variables(Map.of("id", album, "item", items.get(1))).execute()
                .path("albums.totalCount").entity(Integer.class).isEqualTo(0)
                .path("item").valueIsNull();
        graphQl(EDITOR).document(query).variables(Map.of("id", album, "item", items.get(1))).execute()
                .path("album.itemCount").entity(Integer.class).isEqualTo(2)
                .path("item.effectiveVisibility").entity(String.class).isEqualTo("PARTICIPANTS");
    }

    @Test
    void onlyAnAlbumAboutASpexIsForParticipantsAndNeverAnItem() throws Exception {
        final String withoutSpex = graphQl(EDITOR).document("mutation { albumCreate(input: {title: \"Sittning\"}) { id } }").execute()
                .path("albumCreate.id").entity(String.class).get();
        final String album = createAlbum("PARTICIPANTS");
        final List<String> items = readyPhotos(album, folder, "Repetition");

        expectError(graphQl(EDITOR).document("mutation($id: ID!) { albumSetVisibility(id: $id, visibility: PARTICIPANTS) { album { id } } }")
                .variable("id", withoutSpex).execute(), "BAD_REQUEST");
        expectError(graphQl(EDITOR).document("mutation($ids: [ID!]!) { itemsUpdate(ids: $ids, input: {visibility: PARTICIPANTS}) { items { id } } }")
                .variable("ids", items).execute(), "BAD_REQUEST");
        expectError(graphQl(EDITOR).document("mutation($id: ID!) { albumUpdate(id: $id, input: {title: \"Utan spex\", spexIds: []}) { id } }")
                .variable("id", album).execute(), "BAD_REQUEST");
        // With its items, they are for members and follow the album
        graphQl(EDITOR).document("mutation($id: ID!) { albumSetVisibility(id: $id, visibility: PARTICIPANTS, items: true) { album { visibilityCounts { visibility count } } } }")
                .variable("id", album).execute().errors().verify()
                .path("albumSetVisibility.album.visibilityCounts[?(@.visibility == 'MEMBERS')].count").entityList(Integer.class).containsExactly(1);
    }

    @Test
    void photosLeaveAnAlbumForParticipantsForOneMorePeopleSeeOnlyWhenConfirmed() throws Exception {
        final String party = createAlbum("PARTICIPANTS");
        final String members = createAlbum("MEMBERS");
        final List<String> items = readyPhotos(party, folder, "Cast-fest", "Efterfest");
        final String move = "mutation($ids: [ID!]!, $to: ID, $ok: Boolean) { itemsUpdate(ids: $ids, input: {albumId: $to}, widerAudience: $ok) { items { album { id } } } }";
        final String merge = "mutation($to: ID!, $from: [ID!]!, $ok: Boolean) { albumsMerge(targetId: $to, sourceIds: $from, widerAudience: $ok) { moved } }";

        expectError(graphQl(EDITOR).document(move).variables(Map.of("ids", items.subList(0, 1), "to", members)).execute(), "WIDER_AUDIENCE");
        expectError(graphQl(EDITOR).document(merge).variables(Map.of("to", members, "from", List.of(party))).execute(), "WIDER_AUDIENCE");
        expectError(graphQl(VIEWER).document(merge).variables(Map.of("to", members, "from", List.of(party), "ok", true)).execute(), "FORBIDDEN");
        graphQl(VIEWER).document("query($id: ID!) { item(id: $id) { id } }").variable("id", items.getFirst()).execute()
                .path("item").valueIsNull();

        // One split off is still for those active in the spex, and not waiting to be published for every member
        graphQl(EDITOR).document("mutation($id: ID!, $ids: [ID!]!) { albumSplit(id: $id, itemIds: $ids, title: \"Efterfest\") { visibility } }")
                .variables(Map.of("id", party, "ids", items.subList(1, 2))).execute()
                .path("albumSplit.visibility").entity(String.class).isEqualTo("PARTICIPANTS");

        graphQl(EDITOR).document(merge).variables(Map.of("to", members, "from", List.of(party), "ok", true)).execute()
                .path("albumsMerge.moved").entity(Integer.class).isEqualTo(1);
        graphQl(VIEWER).document("query($id: ID!) { item(id: $id) { id } }").variable("id", items.getFirst()).execute()
                .path("item.id").entity(String.class).isEqualTo(items.getFirst());
        graphQl(VIEWER).document("query($id: ID!) { item(id: $id) { id } }").variable("id", items.get(1)).execute()
                .path("item").valueIsNull();
    }

    @Test
    void photosForParticipantsReachNobodyElseThroughAnUnpublishedOrNewAlbum() throws Exception {
        final String party = createAlbum("PARTICIPANTS");
        final String draft = createAlbum("UNPUBLISHED");
        final List<String> items = readyPhotos(party, folder, "Cast-fest", "Efterfest", "Kvar");
        final String visibility = "mutation($id: ID!, $v: Visibility!, $ok: Boolean) { albumSetVisibility(id: $id, visibility: $v, widerAudience: $ok) { album { visibility participantsOnly } } }";
        final String publicItem = "query($id: ID!) { item(id: $id) { id } }";

        setItemVisibility(items.getFirst(), "PUBLIC");

        // Into an unpublished album about the same spex: not published with the others waiting, and asks on its own
        graphQl(EDITOR).document("mutation($ids: [ID!]!, $to: ID) { itemsUpdate(ids: $ids, input: {albumId: $to}) { skipped } }")
                .variables(Map.of("ids", items.subList(0, 1), "to", draft)).execute().errors().verify();
        graphQl(EDITOR).document("{ albumsToPublish { items } }").execute().path("albumsToPublish").entityList(Object.class).hasSize(0);
        graphQl(EDITOR).document("mutation { albumsPublish { albums } }").execute().path("albumsPublish.albums").entity(Integer.class).isEqualTo(0);
        graphQl(EDITOR).document("mutation($ids: [ID!]) { albumsPublish(ids: $ids, visibility: PUBLIC) { albums } }").variable("ids", List.of(draft)).execute()
                .path("albumsPublish.albums").entity(Integer.class).isEqualTo(0);
        expectError(graphQl(EDITOR).document(visibility).variables(Map.of("id", draft, "v", "MEMBERS")).execute(), "WIDER_AUDIENCE");

        // Reported while marked public; kept, it is still not for visitors once the album is for members
        jdbcClient.sql("""
                INSERT INTO report (uuid, item_id, locale, reason, status, hidden_from, created_at)
                SELECT UUID(), id, 'sv', 'I_AM_IN_IT', 'OPEN', 'PUBLIC', UTC_TIMESTAMP(6) FROM item WHERE uuid = :id""").param("id", items.getFirst()).update();
        graphQl(EDITOR).document(visibility).variables(Map.of("id", draft, "v", "MEMBERS", "ok", true)).execute()
                .path("albumSetVisibility.album.visibility").entity(String.class).isEqualTo("MEMBERS")
                .path("albumSetVisibility.album.participantsOnly").entity(Boolean.class).isEqualTo(false);
        graphQl(VIEWER).document(publicItem).variable("id", items.getFirst()).execute().path("item.id").hasValue();
        graphQl(null).document(publicItem).variable("id", items.getFirst()).execute().path("item").valueIsNull();
        assertThat(jdbcClient.sql("SELECT hidden_from FROM report").query(String.class).single()).isEqualTo("MEMBERS");

        // A new album of the selection is for the same participants
        final String gather = "mutation($ids: [ID!]!) { albumFromItems(title: \"Urval\", itemIds: $ids) { visibility spex { id } itemCount } }";

        expectError(graphQl(VIEWER).document(gather).variable("ids", items.subList(1, 2)).execute(), "FORBIDDEN");
        graphQl(EDITOR).document(gather).variable("ids", items.subList(1, 2)).execute()
                .path("albumFromItems.visibility").entity(String.class).isEqualTo("PARTICIPANTS")
                .path("albumFromItems.spex[*].id").entityList(String.class).containsExactly(SPEX_ID)
                .path("albumFromItems.itemCount").entity(Integer.class).isEqualTo(1);

        // Unpublished for a while, the album is still for participants
        graphQl(EDITOR).document(visibility).variables(Map.of("id", party, "v", "UNPUBLISHED")).execute()
                .path("albumSetVisibility.album.participantsOnly").entity(Boolean.class).isEqualTo(true);
        graphQl(EDITOR).document("mutation { albumsPublish { albums } }").execute().path("albumsPublish.albums").entity(Integer.class).isEqualTo(0);
        graphQl(VIEWER).document(publicItem).variable("id", items.get(2)).execute().path("item").valueIsNull();
    }

    @Test
    void aSpexIsAddedToAnAlbumForParticipantsOnlyWhenConfirmed() {
        final String party = createAlbum("PARTICIPANTS");
        final String other = "00000000-0000-7000-8000-000000000009";
        final String update = "mutation($id: ID!, $spex: [ID!]!, $ok: Boolean) { albumUpdate(id: $id, input: {spexIds: $spex, title: \"Fest\"}, widerAudience: $ok) { spex { id } } }";

        WIREMOCK.stubFor(post(urlEqualTo("/api/graphql")).withRequestBody(containing(other))
                .willReturn(aResponse().withHeader("Content-Type", "application/json").withBody("""
                        {"data": {"spex": {"id": "%s", "year": "1990", "title": "Statyerna", "revival": false, "retired": false,
                                           "parent": null, "poster": null, "category": null}}}""".formatted(other))));

        expectError(graphQl(EDITOR).document(update).variables(Map.of("id", party, "spex", List.of(SPEX_ID, other))).execute(), "WIDER_AUDIENCE");
        expectError(graphQl(VIEWER).document(update).variables(Map.of("id", party, "spex", List.of(SPEX_ID, other), "ok", true)).execute(), "FORBIDDEN");
        graphQl(EDITOR).document(update).variables(Map.of("id", party, "spex", List.of(SPEX_ID, other), "ok", true)).execute()
                .path("albumUpdate.spex[*].id").entityList(String.class).containsExactly(SPEX_ID, other);
    }

    @Test
    void zipsAreForMembersWhoMayDownloadOriginals() throws Exception {
        final String album = createAlbum("MEMBERS");

        readyPhotos(album, folder, "Ett", "Två");

        final int forbidden = http().get().uri("/api/albums/{id}/zip", album).header("Authorization", token(VIEWER))
                .exchange((request, response) -> response.getStatusCode().value());
        final byte[] zip = http().get().uri("/api/albums/{id}/zip", album).header("Authorization", token(EDITOR))
                .retrieve().body(byte[].class);
        final int anonymous = http().get().uri("/api/albums/{id}/zip", album)
                .exchange((request, response) -> response.getStatusCode().value());

        assertThat(forbidden).isEqualTo(403);
        assertThat(anonymous).isEqualTo(401);
        assertThat(zip).isNotNull();
        assertThat(new String(zip, 0, 2, java.nio.charset.StandardCharsets.US_ASCII)).isEqualTo("PK");
    }
}
