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

import nu.fgv.spexgram.server.config.SpexgramProperties;
import org.junit.jupiter.api.Test;
import org.springframework.graphql.client.HttpSyncGraphQlClient;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ParticipationServiceTest {

    @Test
    void afterSpexregisterFailsItIsLeftAloneForAWhile() {
        final HttpSyncGraphQlClient client = mock(HttpSyncGraphQlClient.class, RETURNS_DEEP_STUBS);
        final ParticipationService service = new ParticipationService(client, new SpexgramProperties(null, null, null, null, null, null, null, null, null, null,
                new SpexgramProperties.Spexregister("http://spexregister/api/graphql", Duration.ofMinutes(10)), null));

        when(client.document(anyString()).variable(anyString(), anyString()).executeSync()).thenThrow(new IllegalStateException("timed out"));

        assertThat(service.spexOf("member-1")).isEmpty();
        assertThat(service.spexOf("member-2")).isEmpty();
        assertThat(service.spexOf("member-1")).isEmpty();
        // One timeout, not one per member and request
        verify(client.document(anyString()).variable(anyString(), anyString()), times(1)).executeSync();
    }
}
