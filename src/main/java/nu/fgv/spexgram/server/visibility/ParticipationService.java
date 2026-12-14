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

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import lombok.extern.slf4j.Slf4j;
import nu.fgv.spexgram.server.config.SpexgramProperties;
import org.springframework.graphql.client.ClientGraphQlResponse;
import org.springframework.graphql.client.HttpSyncGraphQlClient;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * The spex a member was active in, from Spexregister (role {@code MEDIA}): the spexare linked to the member's account
 * has a spex activity in each, a revival counting as a spex of its own. Albums for participants are shown to members
 * active in one of their spex (4.1 of the spec). An answer is kept for a while; when Spexregister cannot be reached,
 * or none is configured, the member is taken to be active in none, so that such albums are shown to editors only.
 *
 * @author Anders Jacobsson
 * @since 1.0
 */
@Slf4j
@Service
public class ParticipationService {

    static final String USER_SPEX = """
            query MediaUserSpex($userId: ID!) {
                mediaUserSpex(userId: $userId)
            }""";

    /**
     * After Spexregister fails to answer, it is not asked again for this long: during an outage one request in this
     * time waits for the timeout, not every request of every member.
     */
    static final Duration QUIET_AFTER_FAILURE = Duration.ofSeconds(30);

    private final HttpSyncGraphQlClient graphQlClient;
    private final boolean enabled;
    private final Cache<String, Set<UUID>> answers;
    private volatile long quietUntil;

    public ParticipationService(final HttpSyncGraphQlClient spexregisterGraphQlClient, final SpexgramProperties properties) {
        final SpexgramProperties.Spexregister spexregister = properties.spexregister();
        final Duration keep = spexregister == null || spexregister.participation() == null
                ? Duration.ofMinutes(10) : spexregister.participation();

        this.graphQlClient = spexregisterGraphQlClient;
        this.enabled = spexregister != null && spexregister.graphqlUrl() != null && !spexregister.graphqlUrl().isBlank();
        this.answers = Caffeine.newBuilder().expireAfterWrite(keep).maximumSize(10_000).build();
        this.quietUntil = System.nanoTime();
    }

    /**
     * The spex the member with this Keycloak subject was active in; empty when none, or when Spexregister cannot say.
     */
    public Set<UUID> spexOf(final String subject) {
        if (!enabled) {
            return Set.of();
        }

        final Set<UUID> known = answers.getIfPresent(subject);

        if (known != null) {
            return known;
        }
        if (System.nanoTime() - quietUntil < 0) {
            return Set.of();
        }
        try {
            final ClientGraphQlResponse response = graphQlClient.document(USER_SPEX).variable("userId", subject).executeSync();

            if (!response.isValid() || !response.getErrors().isEmpty()) {
                log.warn("Spexregister answered which spex a member was active in with errors: {}", response.getErrors());
                quiet();
                return Set.of();
            }

            final List<String> ids = response.field("mediaUserSpex").toEntityList(String.class);
            final Set<UUID> spex = ids.stream().filter(Objects::nonNull).map(UUID::fromString).collect(Collectors.toUnmodifiableSet());

            answers.put(subject, spex);
            return spex;
        } catch (final RuntimeException e) {
            // Not kept for the member: the first request after the quiet time asks again
            log.warn("Could not ask Spexregister which spex a member was active in: {}", e.getMessage());
            quiet();
            return Set.of();
        }
    }

    private void quiet() {
        quietUntil = System.nanoTime() + QUIET_AFTER_FAILURE.toNanos();
    }
}
