/*
 * Copyright © 2015 The Gravitee team (http://gravitee.io)
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.gravitee.fetcher.github;

import static com.github.tomakehurst.wiremock.client.WireMock.*;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import io.gravitee.fetcher.api.FetcherException;
import io.gravitee.fetcher.api.Resource;
import io.gravitee.fetcher.api.ResourceNotFoundException;
import io.vertx.core.Vertx;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.springframework.test.util.ReflectionTestUtils;

class GitHubFetcher_FilepathNormalizationTest {

    @RegisterExtension
    static WireMockExtension wiremock = WireMockExtension.newInstance().options(wireMockConfig().dynamicPort()).build();

    private Vertx vertx;

    @BeforeEach
    void setUp() {
        vertx = Vertx.vertx();
    }

    @AfterEach
    void tearDown() throws Exception {
        vertx.close().toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
    }

    @Test
    void should_fetch_content_when_filepath_has_no_leading_slash() throws Exception {
        stubContent();

        GitHubFetcher fetcher = fetcher("path/to/file");
        Resource resource = fetcher.fetch();

        assertThat(resource).isNotNull();
        assertThat(new String(resource.getContent().readAllBytes())).isEqualTo("Gravitee.io is awesome!");
    }

    @Test
    void should_request_the_normalized_filepath_when_the_file_is_missing() {
        wiremock.stubFor(get(urlEqualTo("/repos/owner/myrepo/contents/path/to/unknown?ref=sha1")).willReturn(aResponse().withStatus(404)));

        GitHubFetcher fetcher = fetcher("/path/to/unknown");

        assertThatThrownBy(fetcher::fetch).isInstanceOf(ResourceNotFoundException.class).hasMessage("Unable to fetch GitHub content");
        wiremock.verify(getRequestedFor(urlEqualTo("/repos/owner/myrepo/contents/path/to/unknown?ref=sha1")));
    }

    @Test
    void should_request_the_same_file_whether_the_stored_filepath_is_encoded_or_not() throws Exception {
        for (String filepath : List.of("/docs/My File.md", "/docs/My%20File.md")) {
            assertRequests(filepath, "sha1", "/repos/owner/myrepo/contents/docs/My%20File.md?ref=sha1");
        }
    }

    @Test
    void should_request_the_same_branch_whether_the_stored_ref_is_encoded_or_not() throws Exception {
        for (String ref : List.of("feature/foo#1", "feature%2Ffoo%231")) {
            assertRequests("/file.md", ref, "/repos/owner/myrepo/contents/file.md?ref=feature/foo%231");
        }
    }

    @Test
    void should_keep_a_plus_sign_and_a_percent_sign_that_is_not_an_escape() throws Exception {
        assertRequests("/docs/c++.md", "sha1", "/repos/owner/myrepo/contents/docs/c%2B%2B.md?ref=sha1");
        assertRequests("/docs/100% done.md", "sha1", "/repos/owner/myrepo/contents/docs/100%25%20done.md?ref=sha1");
    }

    @Test
    void should_refuse_encoded_dot_segments() {
        assertThatThrownBy(fetcher("/docs/%2e%2e/secret")::fetch)
            .isInstanceOf(FetcherException.class)
            .hasMessageContaining("must not contain empty, '.' or '..' segments");
        wiremock.verify(0, anyRequestedFor(anyUrl()));
    }

    private void assertRequests(String filepath, String ref, String expectedUrl) throws Exception {
        wiremock.resetAll();
        wiremock.stubFor(get(urlEqualTo(expectedUrl)).willReturn(aResponse().withStatus(200).withBody("{\"content\": \"b2s=\"}")));
        GitHubFetcher fetcher = fetcher(filepath);
        ((GitHubFetcherConfiguration) fetcher.getConfiguration()).setBranchOrTag(ref);

        assertThat(new String(fetcher.fetch().getContent().readAllBytes())).isEqualTo("ok");
    }

    private void stubContent() {
        String encodedContent = Base64.getEncoder().encodeToString("Gravitee.io is awesome!".getBytes());
        wiremock.stubFor(
            get(urlEqualTo("/repos/owner/myrepo/contents/path/to/file?ref=sha1")).willReturn(
                aResponse().withStatus(200).withBody("{\"content\": \"" + encodedContent + "\"}")
            )
        );
    }

    private GitHubFetcher fetcher(String filepath) {
        GitHubFetcherConfiguration config = new GitHubFetcherConfiguration();
        config.setOwner("owner");
        config.setRepository("myrepo");
        config.setFilepath(filepath);
        config.setGithubUrl(wiremock.baseUrl());
        config.setBranchOrTag("sha1");
        GitHubFetcher fetcher = new GitHubFetcher(config);
        ReflectionTestUtils.setField(fetcher, "httpClientTimeout", 10_000);
        ReflectionTestUtils.setField(fetcher, "mapper", new ObjectMapper());
        fetcher.setVertx(vertx);
        return fetcher;
    }
}
