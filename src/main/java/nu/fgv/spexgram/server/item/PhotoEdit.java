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
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * A photo's edits as an editor makes them: turned clockwise, then mirrored left to right, then the part kept, measured
 * in fractions of what the turning and mirroring gave, as the editor sees it. Immich takes them the other way round
 * ({@link ImmichClient.Edit}): the crop first, in pixels of the unedited photo, then the rotation, then the mirroring.
 *
 * @param rotation clockwise, in degrees: 0, 90, 180 or 270
 * @param mirrored mirrored left to right, after the rotation
 * @param crop     the part kept; null for all of it
 * @author Anders Jacobsson
 * @since 1.0
 */
public record PhotoEdit(int rotation, boolean mirrored, @Nullable Crop crop) {

    /**
     * A crop this close to the whole photo is none.
     */
    static final double WHOLE = 0.999;
    private static final double SLACK = 1e-6;

    public static final PhotoEdit NONE = new PhotoEdit(0, false, null);

    /**
     * Checks the edit and leaves out a crop of the whole photo.
     *
     * @throws BadRequestException for another rotation or a crop outside the photo
     */
    public PhotoEdit normalized() {
        if (rotation != 0 && rotation != 90 && rotation != 180 && rotation != 270) {
            throw new BadRequestException("error.item.edit");
        }
        if (crop == null) {
            return this;
        }
        if (!crop.isValid()) {
            throw new BadRequestException("error.item.edit");
        }
        return crop.width() >= WHOLE && crop.height() >= WHOLE ? new PhotoEdit(rotation, mirrored, null) : this;
    }

    public boolean isNone() {
        return rotation == 0 && !mirrored && crop == null;
    }

    /**
     * Immich's edits for this one, for a photo of the size given before edits.
     */
    public List<ImmichClient.Edit> toImmich(final ImmichClient.Size source) {
        final List<ImmichClient.Edit> edits = new ArrayList<>();

        if (crop != null) {
            // Undo the mirroring, then the rotation: the crop as a part of the unedited photo
            final Crop unmirrored = mirrored ? crop.mirror() : crop;
            final Crop unedited = unmirrored.rotate((360 - rotation) % 360);
            final int x = clamp((int) Math.round(unedited.x() * source.width()), 0, source.width() - 1);
            final int y = clamp((int) Math.round(unedited.y() * source.height()), 0, source.height() - 1);
            final int width = clamp((int) Math.round(unedited.width() * source.width()), 1, source.width() - x);
            final int height = clamp((int) Math.round(unedited.height() * source.height()), 1, source.height() - y);

            edits.add(new ImmichClient.Edit("crop", Map.of("x", x, "y", y, "width", width, "height", height)));
        }
        if (rotation != 0) {
            edits.add(new ImmichClient.Edit("rotate", Map.of("angle", rotation)));
        }
        if (mirrored) {
            edits.add(new ImmichClient.Edit("mirror", Map.of("axis", "horizontal")));
        }
        return edits;
    }

    /**
     * The edit Immich's edits make, for a photo of the size given before edits; also any order of rotations and
     * mirrorings, as Immich's own editor makes them.
     */
    public static PhotoEdit fromImmich(final List<ImmichClient.Edit> edits, final ImmichClient.Size source) {
        Crop crop = null;
        int rotation = 0;
        boolean mirrored = false;

        for (final ImmichClient.Edit edit : edits) {
            final Map<String, Object> parameters = edit.parameters();

            switch (edit.action()) {
                case "crop" -> crop = new Crop(number(parameters, "x") / source.width(), number(parameters, "y") / source.height(),
                        number(parameters, "width") / source.width(), number(parameters, "height") / source.height());
                case "rotate" -> {
                    final int angle = (int) number(parameters, "angle");

                    // Turning a mirrored photo clockwise is mirroring one turned the other way
                    rotation = Math.floorMod(mirrored ? rotation - angle : rotation + angle, 360);
                }
                case "mirror" -> {
                    mirrored = !mirrored;
                    if ("vertical".equals(parameters.get("axis"))) {
                        // Top to bottom is left to right and half a turn
                        rotation = (rotation + 180) % 360;
                    }
                }
                default -> {
                    // Nothing else changes the photo's shape
                }
            }
        }
        if (crop != null) {
            crop = crop.rotate(rotation);
            if (mirrored) {
                crop = crop.mirror();
            }
        }
        return new PhotoEdit(rotation, mirrored, crop).normalized();
    }

    private static double number(final Map<String, Object> parameters, final String name) {
        return parameters.get(name) instanceof final Number number ? number.doubleValue() : 0;
    }

    private static int clamp(final int value, final int min, final int max) {
        return Math.max(min, Math.min(max, value));
    }

    /**
     * A part of a photo, in fractions of its width and height from the top left.
     */
    public record Crop(double x, double y, double width, double height) {

        boolean isValid() {
            return x >= 0 && y >= 0 && width > 0 && height > 0 && x + width <= 1 + SLACK && y + height <= 1 + SLACK;
        }

        /**
         * The same part once the photo is mirrored left to right.
         */
        Crop mirror() {
            return new Crop(1 - x - width, y, width, height);
        }

        /**
         * The same part once the photo is turned clockwise by the angle.
         */
        Crop rotate(final int angle) {
            return switch (angle) {
                case 90 -> new Crop(1 - y - height, x, height, width);
                case 180 -> new Crop(1 - x - width, 1 - y - height, width, height);
                case 270 -> new Crop(y, 1 - x - width, height, width);
                default -> this;
            };
        }
    }
}
