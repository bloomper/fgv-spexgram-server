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

import nu.fgv.spexgram.server.visibility.Visibility;
import org.springframework.data.domain.Sort;
import org.springframework.data.jpa.repository.EntityGraph;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.JpaSpecificationExecutor;
import org.springframework.data.jpa.repository.Query;

import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Repository for {@link Album}. Queries for viewers go through {@code ItemSpecifications}.
 *
 * @author Anders Jacobsson
 * @since 1.0
 */
public interface AlbumRepository extends JpaRepository<Album, Long>, JpaSpecificationExecutor<Album> {

    Optional<Album> findByUuid(UUID uuid);

    List<Album> findByUuidIn(Collection<UUID> uuids);

    /**
     * The albums with their spex, for use outside a transaction, e.g. as items refer to them in GraphQL.
     */
    @EntityGraph(attributePaths = "spex")
    List<Album> findWithSpexByUuidIn(Collection<UUID> uuids);

    List<Album> findByTrashedAtIsNotNullOrderByTrashedAtDesc();

    /**
     * Albums of a visibility outside the trash that no member's suggestion waits on and that are not only for
     * participants, e.g. the unpublished ones to publish after an import.
     */
    List<Album> findByVisibilityAndTrashedAtIsNullAndSuggestedByIsNullAndParticipantsOnlyFalse(Visibility visibility, Sort sort);

    @Query("SELECT DISTINCT a FROM Album a JOIN a.spex s")
    List<Album> findWithSpex();
}
