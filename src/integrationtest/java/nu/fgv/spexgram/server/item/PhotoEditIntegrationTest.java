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

import nu.fgv.spexgram.server.AbstractIntegrationTest;
import nu.fgv.spexgram.server.immich.ImmichClient;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.web.client.RestClient;

import javax.imageio.ImageIO;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.http.HttpClient;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

/**
 * Editing photos in Immich (5.4 of the spec): turned, mirrored and cropped as the editor sees them, the original kept,
 * and new media addresses with the new size once Immich has made the edited thumbnails.
 *
 * @author Anders Jacobsson
 * @since 1.0
 */
class PhotoEditIntegrationTest extends AbstractIntegrationTest {

    private static final String EDIT = """
            mutation($id: ID!, $edit: PhotoEditInput!) { itemEditPhoto(id: $id, edit: $edit) { id editPending } }""";
    private static final String READ = """
            query($id: ID!) { itemPhotoEdit(id: $id) { rotation mirrored crop { x y width height } sourceUrl sourceWidth sourceHeight } }""";
    private static final String ITEM = "query($id: ID!) { item(id: $id) { width height editPending media { thumbnailUrl previewUrl originalUrl } } }";

    @TempDir
    private Path folder;

    /**
     * 640 × 480: the top left quarter red, the rest blue.
     */
    private Path redCorner() throws IOException {
        final BufferedImage image = new BufferedImage(640, 480, BufferedImage.TYPE_INT_RGB);
        final Graphics2D g = image.createGraphics();

        g.setColor(Color.BLUE);
        g.fillRect(0, 0, 640, 480);
        g.setColor(Color.RED);
        g.fillRect(0, 0, 320, 240);
        g.dispose();

        final Path file = folder.resolve("hornet.png");

        ImageIO.write(image, "png", file.toFile());
        return file;
    }

    private static boolean red(final BufferedImage image, final double x, final double y) {
        final Color color = new Color(image.getRGB((int) (x * image.getWidth()), (int) (y * image.getHeight())));

        return color.getRed() > 200 && color.getBlue() < 60;
    }

    private BufferedImage preview(final String asset, final boolean edited) throws IOException {
        final byte[] bytes = RestClient.builder().baseUrl(immichUrl())
                .requestFactory(new JdkClientHttpRequestFactory(HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build()))
                .build().get().uri("/api/assets/{id}/thumbnail?size=preview&edited={edited}", asset, edited)
                .header(ImmichClient.API_KEY_HEADER, Files.readString(DATA.resolve("immich-media-key/media.key")))
                .retrieve().body(byte[].class);

        return ImageIO.read(new ByteArrayInputStream(bytes));
    }

    private void awaitEdited(final String id) throws InterruptedException {
        final Instant deadline = Instant.now().plus(Duration.ofMinutes(2));

        do {
            Thread.sleep(1_000);
            processing.poll();
        } while (jdbcClient.sql("SELECT edit_pending_since IS NOT NULL FROM item WHERE uuid = :id").param("id", id).query(Boolean.class).single()
                && Instant.now().isBefore(deadline));
    }

    @Test
    void anEditorTurnsAndCropsAPhotoWhichGetsNewAddressesOnceImmichHasMadeItsThumbnails() throws Exception {
        final String album = createAlbum("MEMBERS");
        final String id = graphQl(EDITOR)
                .document("mutation($album: ID!, $uploads: [String!]!) { itemsAdd(albumId: $album, uploadIds: $uploads) { item { id } } }")
                .variables(Map.of("album", album, "uploads", List.of(upload(EDITOR, redCorner()))))
                .execute().path("itemsAdd[0].item.id").entity(String.class).get();

        awaitReady(List.of(id));

        final String asset = jdbcClient.sql("SELECT immich_asset_id FROM item WHERE uuid = :id").param("id", id).query(String.class).single();
        final String before = graphQl(EDITOR).document(ITEM).variable("id", id).execute().path("item.media.thumbnailUrl").entity(String.class).get();

        graphQl(EDITOR).document(READ).variable("id", id).execute()
                .path("itemPhotoEdit.rotation").entity(Integer.class).isEqualTo(0)
                .path("itemPhotoEdit.crop").valueIsNull()
                .path("itemPhotoEdit.sourceWidth").entity(Integer.class).isEqualTo(640)
                .path("itemPhotoEdit.sourceUrl").entity(String.class).matches(url -> url.contains(asset + "/source/"));

        // Turned clockwise the photo stands, 480 × 640, its left half on top: keep that
        graphQl(EDITOR).document(EDIT)
                .variables(Map.of("id", id, "edit", Map.of("rotation", 90, "crop", Map.of("x", 0, "y", 0, "width", 1, "height", 0.5))))
                .execute()
                .path("itemEditPhoto.editPending").entity(Boolean.class).isEqualTo(true);
        // Members are shown the old version until the new one is ready, and never told it is coming
        graphQl(VIEWER).document(ITEM).variable("id", id).execute()
                .path("item.editPending").entity(Boolean.class).isEqualTo(false);

        awaitEdited(id);

        graphQl(VIEWER).document(ITEM).variable("id", id).execute()
                .path("item.width").entity(Integer.class).isEqualTo(480)
                .path("item.height").entity(Integer.class).isEqualTo(320)
                .path("item.media.thumbnailUrl").entity(String.class).satisfies(url -> assertThat(url).contains(asset + ".1/thumbnail/").isNotEqualTo(before));

        // Turned clockwise, the photo's top, where the red corner is, is at the right
        final BufferedImage edited = preview(asset, true);

        assertThat(edited.getWidth()).isGreaterThan(edited.getHeight());
        assertThat(red(edited, 0.75, 0.5)).as("right half red").isTrue();
        assertThat(red(edited, 0.25, 0.5)).as("left half blue").isFalse();
        // The original is as it was
        assertThat(preview(asset, false).getWidth()).isEqualTo(640);

        graphQl(EDITOR).document(READ).variable("id", id).execute()
                .path("itemPhotoEdit.rotation").entity(Integer.class).isEqualTo(90)
                .path("itemPhotoEdit.mirrored").entity(Boolean.class).isEqualTo(false)
                .path("itemPhotoEdit.crop.y").entity(Double.class).satisfies(y -> assertThat(y).isCloseTo(0, within(0.01)))
                .path("itemPhotoEdit.crop.height").entity(Double.class).satisfies(height -> assertThat(height).isCloseTo(0.5, within(0.01)));

        // No edits undo them
        graphQl(EDITOR).document(EDIT).variables(Map.of("id", id, "edit", Map.of())).execute().errors().verify();
        awaitEdited(id);
        graphQl(VIEWER).document(ITEM).variable("id", id).execute()
                .path("item.width").entity(Integer.class).isEqualTo(640)
                .path("item.media.thumbnailUrl").entity(String.class).matches(url -> url.contains(asset + ".2/thumbnail/"));
        assertThat(jdbcClient.sql("SELECT COUNT(*) FROM audit_entry WHERE entity_id = :id AND action = 'EDIT'").param("id", id).query(Long.class).single())
                .isEqualTo(2);
    }

    @Test
    void onlyEditorsEditPhotosAndOnlyByQuarterTurns() throws Exception {
        final String id = readyPhotos(createAlbum("MEMBERS"), folder, "Finalen").getFirst();

        expectError(graphQl(VIEWER).document(EDIT).variables(Map.of("id", id, "edit", Map.of("rotation", 90))).execute(), "FORBIDDEN");
        expectError(graphQl(VIEWER).document(READ).variable("id", id).execute(), "FORBIDDEN");
        expectError(graphQl(EDITOR).document(EDIT).variables(Map.of("id", id, "edit", Map.of("rotation", 45))).execute(), "BAD_REQUEST");
        expectError(graphQl(EDITOR).document(EDIT)
                .variables(Map.of("id", id, "edit", Map.of("crop", Map.of("x", 0.5, "y", 0, "width", 0.6, "height", 1)))).execute(), "BAD_REQUEST");
    }
}
