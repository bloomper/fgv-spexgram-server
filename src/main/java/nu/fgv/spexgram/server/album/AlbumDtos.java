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

import nu.fgv.spexgram.server.album.AlbumKindService.AlbumKindDto;
import nu.fgv.spexgram.server.visibility.Visibility;
import org.jspecify.annotations.Nullable;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * Albums as the GraphQL API shows and takes them.
 *
 * @author Anders Jacobsson
 * @since 1.0
 */
public final class AlbumDtos {

    private AlbumDtos() {
    }

    /**
     * An album. Its cover, item count and items depend on the viewer and are resolved per field.
     *
     * @param participantsOnly whether an unpublished album is only for participants once published
     * @param suggested   whether a member suggested it and it waits for review
     * @param coverItemId the chosen cover
     */
    public record AlbumDto(UUID id, String title, AlbumKindDto kind, List<AlbumSpexDto> spex, @Nullable String dateFrom,
                           @Nullable String dateTo, @Nullable String place, @Nullable String description,
                           Visibility visibility, boolean participantsOnly, boolean suggested, @Nullable Long coverItemId,
                           @Nullable Instant trashedAt, Instant createdAt, @Nullable Instant lastModifiedAt) {
    }

    /**
     * A spex of an album, with how many albums the viewer sees of it where that is asked for.
     */
    public record AlbumSpexDto(UUID id, @Nullable String title, @Nullable Integer year, @Nullable Boolean revival,
                               @Nullable UUID parentId, UUID familyId, @Nullable UUID categoryId,
                               @Nullable String categoryName, @Nullable String premiere, @Nullable String posterUrl,
                               @Nullable Integer albumCount) {

        static AlbumSpexDto of(final SpexRef ref, final @Nullable Integer albumCount) {
            return new AlbumSpexDto(ref.getId(), ref.getTitle(), ref.getYear(), ref.getRevival(), ref.getParentId(),
                    ref.familyId(), ref.getCategoryId(), ref.getCategoryName(),
                    ref.getPremiere() == null ? null : ref.getPremiere().toString(), ref.getPosterUrl(), albumCount);
        }
    }

    /**
     * An album as an item refers to it, with its spex for the viewer's info panel.
     */
    public record AlbumRef(UUID id, String title, Visibility visibility, List<AlbumSpexDto> spex) {

        public static AlbumRef of(final Album album) {
            return new AlbumRef(album.getUuid(), album.getTitle(), album.getVisibility(),
                    album.getSpex().stream().map(ref -> AlbumSpexDto.of(ref, null)).toList());
        }
    }

    public record AlbumPage(List<AlbumDto> albums, long totalCount, int page, int size) {
    }

    /**
     * @param decade the first year of a decade, e.g. 1980
     * @param place  an album's place, ignoring case
     */
    public record AlbumFilter(@Nullable UUID categoryId, @Nullable Integer year, @Nullable UUID spexId,
                              @Nullable UUID kindId, @Nullable Visibility visibility, @Nullable Integer decade,
                              @Nullable String place) {

        public AlbumFilter(final @Nullable UUID categoryId, final @Nullable Integer year, final @Nullable UUID spexId,
                           final @Nullable UUID kindId, final @Nullable Visibility visibility) {
            this(categoryId, year, spexId, kindId, visibility, null, null);
        }
    }

    /**
     * A place albums were photographed at, with how many of them the viewer may see.
     */
    public record PlaceDto(String name, int albumCount) {
    }

    public record AlbumInput(@Nullable List<UUID> spexIds, @Nullable String title, @Nullable UUID kindId,
                             @Nullable String dateFrom, @Nullable String dateTo, @Nullable String place,
                             @Nullable String description) {
    }

    public record CategoryDto(UUID id, String name, int albumCount) {
    }

    public record VisibilityCount(Visibility visibility, int count) {
    }

    /**
     * @param skipped how many items kept their visibility because an open report hides them
     */
    public record AlbumVisibilityResult(AlbumDto album, int skipped) {
    }

    /**
     * An unpublished album waiting to be published, e.g. after an import.
     *
     * @param items how many of its unpublished items are published with it
     * @param held  how many of its unpublished items are left as they are: contributions waiting for review and items
     *              an open report hides
     */
    public record AlbumToPublish(AlbumDto album, int items, int held) {
    }

    /**
     * @param albums how many albums were published
     * @param items  how many of their items were published with them
     */
    public record AlbumsPublishResult(int albums, int items) {
    }
}
