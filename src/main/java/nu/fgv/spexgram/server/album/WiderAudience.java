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

import nu.fgv.spexgram.server.item.Item;
import nu.fgv.spexgram.server.item.ItemRepository;
import nu.fgv.spexgram.server.util.error.WiderAudienceException;
import nu.fgv.spexgram.server.visibility.Visibility;

import java.util.Collection;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * Keeps an editor from showing photos to more people by accident. Items carry no mark of being for participants, their
 * album does (4.1 of the spec): it is for participants, or an unpublished one that is once it is published
 * ({@link Album#isForParticipants()}). What would show them to others is refused until the editor confirms it: moving
 * them to an album more people see, publishing their album for more people, and adding a spex to it.
 *
 * @author Anders Jacobsson
 * @since 1.0
 */
public final class WiderAudience {

    private WiderAudience() {
    }

    /**
     * Whether people who may not see the album for participants would see its items in the other one, once that is
     * published as it is meant to be: an album for members or the public, or about a spex the first is not about.
     */
    static boolean widens(final Album from, final Album to) {
        if (!from.isForParticipants() || from.getUuid().equals(to.getUuid())) {
            return false;
        }
        return switch (to.getVisibility()) {
            case UNPUBLISHED, PARTICIPANTS -> !spexIds(from).containsAll(spexIds(to));
            case MEMBERS, PUBLIC -> true;
        };
    }

    /**
     * Before items are moved between albums: refuses to take them out of albums for participants to one more people see,
     * unless the editor has confirmed it. An unpublished album that takes them unasked is for participants from then on,
     * so that publishing it asks and bulk publishing leaves it out.
     */
    public static void beforeMove(final Collection<Album> from, final Album to, final boolean confirmed) {
        final List<Album> narrower = from.stream().distinct().filter(album -> album.isForParticipants() && !album.getUuid().equals(to.getUuid())).toList();
        final List<Album> refused = confirmed ? List.of() : narrower.stream().filter(album -> widens(album, to)).toList();

        if (!refused.isEmpty()) {
            throw new WiderAudienceException("error.album.wider." + to.getVisibility().name(),
                    refused.stream().map(album -> quoted(album.getTitle())).collect(Collectors.joining(", ")), to.getTitle());
        }
        if (!confirmed && !narrower.isEmpty() && to.getVisibility() == Visibility.UNPUBLISHED) {
            to.setParticipantsOnly(true);
        }
    }

    /**
     * Refuses to publish an album for participants for members or the public, unless the editor has confirmed it.
     */
    static void beforePublishing(final Album album, final Visibility visibility, final boolean confirmed) {
        if (!confirmed && album.isForParticipants() && (visibility == Visibility.MEMBERS || visibility == Visibility.PUBLIC)) {
            throw new WiderAudienceException("error.album.wider.publish." + visibility.name(), album.getTitle());
        }
    }

    /**
     * Refuses to add spex to an album for participants, whose participants would then see it, unless the editor has
     * confirmed it.
     */
    static void beforeSpexChange(final Album album, final List<SpexRef> spex, final boolean confirmed) {
        final Set<UUID> current = spexIds(album);
        final List<SpexRef> added = spex.stream().filter(ref -> !current.contains(ref.getId())).toList();

        if (!confirmed && album.isForParticipants() && !added.isEmpty()) {
            throw new WiderAudienceException("error.album.wider.spex", album.getTitle(),
                    added.stream().map(ref -> quoted(ref.getYear() == null ? ref.getTitle() : ref.getTitle() + " " + ref.getYear()))
                            .collect(Collectors.joining(", ")));
        }
    }

    /**
     * Items leaving participants for members, with their album or to another: one marked public was never shown to
     * visitors, and would be from now on, so it becomes a members' item, also when an open report gives it back what it
     * had.
     */
    static void notPublic(final Collection<Item> items, final ItemRepository repository) {
        if (items.isEmpty()) {
            return;
        }
        repository.notPublicAfterOpenReports(items);
        items.stream().filter(item -> item.getVisibility() == Visibility.PUBLIC).forEach(item -> item.setVisibility(Visibility.MEMBERS));
    }

    /**
     * The items among these that a move takes out of albums for participants to one for others that is not public; asked
     * after {@link #beforeMove}.
     */
    private static List<Item> leaving(final Collection<Item> items, final Album to) {
        return to.isForParticipants() || to.getVisibility() == Visibility.PUBLIC ? List.of()
                : items.stream().filter(item -> item.getAlbum() != null && item.getAlbum().isForParticipants()).toList();
    }

    /**
     * As {@link #beforeMove(Collection, Album, boolean)} for these items' albums; those leaving participants for members
     * are not public.
     */
    public static void beforeMove(final Collection<Item> items, final Album to, final boolean confirmed, final ItemRepository repository) {
        beforeMove(items.stream().map(Item::getAlbum).filter(Objects::nonNull).toList(), to, confirmed);
        notPublic(leaving(items, to), repository);
    }

    private static String quoted(final String title) {
        return "\"" + title + "\"";
    }

    static Set<UUID> spexIds(final Album album) {
        return album.getSpex().stream().map(SpexRef::getId).collect(Collectors.toSet());
    }
}
