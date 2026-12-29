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

import nu.fgv.spexgram.server.util.error.WiderAudienceException;
import nu.fgv.spexgram.server.visibility.Visibility;

import java.util.Collection;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * Keeps an editor from showing photos to more people by accident: items carry no mark of being for participants, their
 * album does (4.1 of the spec), so moving them to another album may show them to every member or, those marked public,
 * to everyone.
 *
 * @author Anders Jacobsson
 * @since 1.0
 */
public final class WiderAudience {

    private WiderAudience() {
    }

    /**
     * Whether people who may not see the album for participants would see its items in the other one: an album for
     * members or the public, or for participants of a spex the first is not about.
     */
    static boolean widens(final Album from, final Album to) {
        if (from.getVisibility() != Visibility.PARTICIPANTS || from.getUuid().equals(to.getUuid())) {
            return false;
        }
        return switch (to.getVisibility()) {
            case UNPUBLISHED -> false;
            case PARTICIPANTS -> !spexIds(from).containsAll(spexIds(to));
            case MEMBERS, PUBLIC -> true;
        };
    }

    /**
     * Refuses to move items out of albums for participants to one more people see, unless the editor has confirmed it.
     */
    public static void requireConfirmed(final Collection<Album> from, final Album to, final boolean confirmed) {
        final List<Album> narrower = confirmed ? List.of() : from.stream().distinct().filter(album -> widens(album, to)).toList();

        if (!narrower.isEmpty()) {
            throw new WiderAudienceException("error.album.wider." + to.getVisibility().name(),
                    narrower.stream().map(album -> "\"" + album.getTitle() + "\"").collect(Collectors.joining(", ")), to.getTitle());
        }
    }

    private static Set<UUID> spexIds(final Album album) {
        return album.getSpex().stream().map(SpexRef::getId).collect(Collectors.toSet());
    }
}
