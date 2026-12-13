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

import nu.fgv.spexgram.server.immich.ImmichClient;
import nu.fgv.spexgram.server.util.error.BadRequestException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.within;

/**
 * A photo's edits as the editor sees them, and as Immich takes them: the crop first, in pixels of the unedited photo,
 * then the clockwise rotation, then the mirroring.
 *
 * @author Anders Jacobsson
 * @since 1.0
 */
class PhotoEditTest {

    private static final ImmichClient.Size LANDSCAPE = new ImmichClient.Size(4000, 3000);

    private static ImmichClient.Edit crop(final int x, final int y, final int width, final int height) {
        return new ImmichClient.Edit("crop", Map.of("x", x, "y", y, "width", width, "height", height));
    }

    @Test
    void turningAndMirroringAreImmichsRotationAndMirror() {
        assertThat(new PhotoEdit(90, true, null).toImmich(LANDSCAPE)).containsExactly(
                new ImmichClient.Edit("rotate", Map.of("angle", 90)),
                new ImmichClient.Edit("mirror", Map.of("axis", "horizontal")));
        assertThat(PhotoEdit.NONE.toImmich(LANDSCAPE)).isEmpty();
    }

    @Test
    void aCropOfTheUneditedPhotoIsInItsPixels() {
        // The top left quarter
        assertThat(new PhotoEdit(0, false, new PhotoEdit.Crop(0, 0, 0.5, 0.5)).toImmich(LANDSCAPE))
                .containsExactly(crop(0, 0, 2000, 1500));
    }

    @Test
    void aCropOfATurnedPhotoIsTurnedBackFirst() {
        // Turned clockwise, the unedited photo's left edge is at the top: the top strip of what the editor sees is the
        // left strip of the photo
        assertThat(new PhotoEdit(90, false, new PhotoEdit.Crop(0, 0, 1, 0.25)).toImmich(LANDSCAPE).getFirst())
                .isEqualTo(crop(0, 0, 1000, 3000));
        // Turned anticlockwise, the right edge is at the top
        assertThat(new PhotoEdit(270, false, new PhotoEdit.Crop(0, 0, 1, 0.25)).toImmich(LANDSCAPE).getFirst())
                .isEqualTo(crop(3000, 0, 1000, 3000));
        // Upside down, the top left corner is the bottom right
        assertThat(new PhotoEdit(180, false, new PhotoEdit.Crop(0, 0, 0.5, 0.5)).toImmich(LANDSCAPE).getFirst())
                .isEqualTo(crop(2000, 1500, 2000, 1500));
    }

    @Test
    void aCropOfAMirroredPhotoIsMirroredBackFirst() {
        assertThat(new PhotoEdit(0, true, new PhotoEdit.Crop(0, 0, 0.25, 1)).toImmich(LANDSCAPE).getFirst())
                .isEqualTo(crop(3000, 0, 1000, 3000));
        // Turned clockwise, the photo's top edge is at the right; mirrored, at the left: the left strip seen is its top strip
        assertThat(new PhotoEdit(90, true, new PhotoEdit.Crop(0, 0, 0.25, 1)).toImmich(LANDSCAPE).getFirst())
                .isEqualTo(crop(0, 0, 4000, 750));
    }

    @ParameterizedTest
    @CsvSource({"0, false", "90, false", "180, false", "270, false", "0, true", "90, true", "180, true", "270, true"})
    void immichsEditsReadBackAsTheyWereMade(final int rotation, final boolean mirrored) {
        final PhotoEdit edit = new PhotoEdit(rotation, mirrored, new PhotoEdit.Crop(0.1, 0.2, 0.3, 0.4));
        final PhotoEdit read = PhotoEdit.fromImmich(edit.toImmich(LANDSCAPE), LANDSCAPE);

        assertThat(read.rotation()).isEqualTo(rotation);
        assertThat(read.mirrored()).isEqualTo(mirrored);
        assertThat(read.crop()).isNotNull();
        assertThat(read.crop().x()).isCloseTo(0.1, within(0.001));
        assertThat(read.crop().y()).isCloseTo(0.2, within(0.001));
        assertThat(read.crop().width()).isCloseTo(0.3, within(0.001));
        assertThat(read.crop().height()).isCloseTo(0.4, within(0.001));
    }

    @Test
    void immichsOwnOrderOfTurnsAndMirrorsReadsAsOneTurnAndOneMirror() {
        // Mirrored first, then turned clockwise, is turned anticlockwise, then mirrored
        assertThat(PhotoEdit.fromImmich(List.of(new ImmichClient.Edit("mirror", Map.of("axis", "horizontal")),
                new ImmichClient.Edit("rotate", Map.of("angle", 90))), LANDSCAPE)).isEqualTo(new PhotoEdit(270, true, null));
        // Top to bottom is left to right and half a turn
        assertThat(PhotoEdit.fromImmich(List.of(new ImmichClient.Edit("mirror", Map.of("axis", "vertical"))), LANDSCAPE))
                .isEqualTo(new PhotoEdit(180, true, null));
    }

    @Test
    void aCropOfTheWholePhotoIsNone() {
        assertThat(new PhotoEdit(0, false, new PhotoEdit.Crop(0, 0, 1, 1)).normalized().isNone()).isTrue();
    }

    @Test
    void otherAnglesAndCropsOutsideThePhotoAreRefused() {
        assertThatThrownBy(() -> new PhotoEdit(45, false, null).normalized()).isInstanceOf(BadRequestException.class);
        assertThatThrownBy(() -> new PhotoEdit(0, false, new PhotoEdit.Crop(0.5, 0, 0.6, 1)).normalized())
                .isInstanceOf(BadRequestException.class);
        assertThatThrownBy(() -> new PhotoEdit(0, false, new PhotoEdit.Crop(0, 0, 0, 1)).normalized())
                .isInstanceOf(BadRequestException.class);
    }
}
