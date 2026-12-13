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

package nu.fgv.spexgram.server.config;

import org.jspecify.annotations.Nullable;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.util.unit.DataSize;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;

/**
 * Spexgram's settings under {@code spexgram.*}.
 *
 * @param timeZone the zone schedules run in and "today" is in
 * @param webUrl   the web's address, for links in emails
 * @author Anders Jacobsson
 * @since 1.0
 */
@ConfigurationProperties(prefix = "spexgram")
public record SpexgramProperties(String timeZone,
                                 Imports imports,
                                 String webUrl,
                                 Keycloak keycloak,
                                 Security security,
                                 Media media,
                                 Immich immich,
                                 Turnstile turnstile,
                                 Mail mail,
                                 Spexipedia spexipedia,
                                 Spexregister spexregister,
                                 Data data) {

    /**
     * @param serviceClientId     {@code fgv-spexgram-service}, which reads editors' email addresses ({@code view-users})
     * @param serviceClientSecret its secret
     */
    public record Keycloak(String url, String realm, String serviceClientId, String serviceClientSecret) {
    }

    /**
     * @param authorizedParties the clients ({@code azp}) whose tokens the API accepts
     * @param clientIpSecret    the secret shared with the web, which sends it with the visitor's address; without it,
     *                          or when it doesn't match, the API ignores the address the caller names
     */
    public record Security(List<String> authorizedParties, String clientIpSecret) {
    }

    /**
     * @param baseUrl       the media hostname's address, e.g. {@code https://media.example.org}
     * @param signingKey    the secret shared with the media server (nginx {@code secure_link})
     * @param linkValidity  how long a signed address is valid
     * @param uploads       the folder of unfinished uploads
     * @param maxUploadSize the largest file the deployment accepts; admins can lower it
     */
    public record Media(String baseUrl, String signingKey, Duration linkValidity, Path uploads,
                        DataSize maxUploadSize) {
    }

    /**
     * @param url           Immich on the internal network, e.g. {@code http://immich-server:2283}
     * @param adminEmail    the email of Immich's admin, Spexgram's system user
     * @param adminPassword its password, from the deployment's secrets
     * @param keysDir       where the API's and the bulk import's API keys are kept
     * @param mediaKeyDir   where the media server's read-only key ({@code media.key}) is kept, alone, so that the media
     *                      server mounts only it; the keys folder when not set
     * @param clipModel     the multilingual CLIP model for search by content
     * @param startupWait   how long the API waits for Immich at start before it keeps trying in the background
     */
    public record Immich(String url, String adminEmail, String adminPassword, Path keysDir, @Nullable Path mediaKeyDir,
                         String clipModel,
                         Duration startupWait) {
    }

    /**
     * @param secretKey Cloudflare Turnstile's secret, for visitors' reports
     * @param verifyUrl Cloudflare's siteverify endpoint
     */
    public record Turnstile(String secretKey, String verifyUrl) {
    }

    public record Mail(String from) {
    }

    /**
     * @param graphqlUrl  Spexipedia's GraphQL API, e.g. {@code http://spexipedia-api:8080/api/graphql}
     * @param webUrl      Spexipedia's web, for links to its pages; empty for none
     * @param syncEnabled whether to follow its change feed
     */
    public record Spexipedia(String graphqlUrl, String webUrl, boolean syncEnabled) {
    }

    /**
     * @param graphqlUrl    Spexregister's GraphQL API, e.g. {@code http://spexregister-api:8080/api/graphql}, asked with
     *                      {@code MEDIA} which spex a member was active in; empty for none, and then albums for those
     *                      active in their spex are seen by editors only
     * @param participation how long the answer for a member is kept
     */
    public record Spexregister(String graphqlUrl, Duration participation) {
    }

    public record Data(boolean importSampleData, String sampleDataSize) {
    }

    /**
     * @param root      files received through the import API, {@code files/<sha256>}
     * @param keepFiles how long a received file is kept when no batch uses it
     */
    public record Imports(java.nio.file.Path root, java.time.Duration keepFiles) {
    }
}
