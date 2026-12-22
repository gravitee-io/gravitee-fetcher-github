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
        for (String filepath : List.of("/docs/My File.md", "/docs/My%20File.md", "docs%2FMy%20File.md")) {
            assertRequests(filepath, "sha1", "/repos/owner/myrepo/contents/docs/My%20File.md?ref=sha1");
        }
    }

    @Test
    void should_request_the_same_file_whether_accented_characters_are_encoded_or_not() throws Exception {
        for (String filepath : List.of("/docs/été 1.md", "/docs/été%201.md", "/docs/%C3%A9t%C3%A9%201.md")) {
            assertRequests(filepath, "sha1", "/repos/owner/myrepo/contents/docs/%C3%A9t%C3%A9%201.md?ref=sha1");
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
        assertRequests("/docs/5%cafe.md", "sha1", "/repos/owner/myrepo/contents/docs/5%25cafe.md?ref=sha1");
    }

    @Test
    void should_keep_encoded_spaces_around_the_filepath() throws Exception {
        assertRequests("%20docs/file.md", "sha1", "/repos/owner/myrepo/contents/%20docs/file.md?ref=sha1");
        assertRequests("%2F%20docs/file.md", "sha1", "/repos/owner/myrepo/contents/%20docs/file.md?ref=sha1");
        assertRequests("/docs/file.md%20", "sha1", "/repos/owner/myrepo/contents/docs/file.md%20?ref=sha1");
        assertRequests(" /docs/file.md ", "sha1", "/repos/owner/myrepo/contents/docs/file.md?ref=sha1");
    }

    @Test
    void should_decode_the_stored_filepath_only_once() throws Exception {
        assertRequests("/docs/100%25.md", "sha1", "/repos/owner/myrepo/contents/docs/100%25.md?ref=sha1");
        assertRequests("/docs/a%2520b.md", "sha1", "/repos/owner/myrepo/contents/docs/a%2520b.md?ref=sha1");
        assertRequests("/docs/%252e%252e/file", "sha1", "/repos/owner/myrepo/contents/docs/%252e%252e/file?ref=sha1");
    }

    @Test
    void should_refuse_a_filepath_with_invalid_segments_once_decoded() {
        for (String filepath : List.of("/docs/%2e%2e/file", "/docs/%2E/file", "/docs/.%2e/file", "/docs/..%2Ffile", "/docs/%20/file")) {
            assertThatThrownBy(fetcher(filepath)::fetch)
                .as(filepath)
                .isInstanceOf(FetcherException.class)
                .hasMessageContaining("must not contain empty, '.' or '..' segments");
        }
        wiremock.verify(0, anyRequestedFor(anyUrl()));
    }

    @Test
    void should_refuse_a_branch_with_invalid_segments_once_decoded() {
        for (String ref : List.of("%2e%2e", "feature%2F..")) {
            assertThatThrownBy(fetcher("/file.md", ref)::fetch)
                .as(ref)
                .isInstanceOf(FetcherException.class)
                .hasMessageContaining("must not contain empty, '.' or '..' segments");
        }
        wiremock.verify(0, anyRequestedFor(anyUrl()));
    }

    @Test
    void should_fetch_a_listed_file_whose_name_contains_a_space() throws Exception {
        GitHubFetcher fetcher = fetcherOnFirstListedFile("docs/a b.md", "/repos/owner/myrepo/contents/docs/a%20b.md?ref=sha1");

        assertThat(new String(fetcher.fetch().getContent().readAllBytes())).isEqualTo("ok");
    }

    @Test
    void should_not_find_a_listed_file_whose_name_contains_an_escape_sequence() throws Exception {
        GitHubFetcher fetcher = fetcherOnFirstListedFile("docs/a%20b.md", "/repos/owner/myrepo/contents/docs/a%2520b.md?ref=sha1");

        assertThatThrownBy(fetcher::fetch).isInstanceOf(ResourceNotFoundException.class);
        wiremock.verify(getRequestedFor(urlEqualTo("/repos/owner/myrepo/contents/docs/a%20b.md?ref=sha1")));
    }

    /** Lists a repository holding one file, then uses the listed name as the file path, as a directory import does. */
    private GitHubFetcher fetcherOnFirstListedFile(String name, String contentUrl) throws Exception {
        wiremock.stubFor(
            get(urlEqualTo("/repos/owner/myrepo/git/trees/sha1?recursive=1")).willReturn(
                aResponse().withStatus(200).withBody("{\"truncated\": false, \"tree\": [{\"type\": \"blob\", \"path\": \"" + name + "\"}]}")
            )
        );
        wiremock.stubFor(get(urlEqualTo(contentUrl)).willReturn(aResponse().withStatus(200).withBody("{\"content\": \"b2s=\"}")));
        String[] files = fetcher("/docs").files();
        assertThat(files).containsExactly("/" + name);
        return fetcher(files[0]);
    }

    private void assertRequests(String filepath, String ref, String expectedUrl) throws Exception {
        wiremock.resetAll();
        wiremock.stubFor(get(urlEqualTo(expectedUrl)).willReturn(aResponse().withStatus(200).withBody("{\"content\": \"b2s=\"}")));

        assertThat(new String(fetcher(filepath, ref).fetch().getContent().readAllBytes())).isEqualTo("ok");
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
        return fetcher(filepath, "sha1");
    }

    private GitHubFetcher fetcher(String filepath, String ref) {
        GitHubFetcherConfiguration config = new GitHubFetcherConfiguration();
        config.setOwner("owner");
        config.setRepository("myrepo");
        config.setFilepath(filepath);
        config.setGithubUrl(wiremock.baseUrl());
        config.setBranchOrTag(ref);
        GitHubFetcher fetcher = new GitHubFetcher(config);
        ReflectionTestUtils.setField(fetcher, "httpClientTimeout", 10_000);
        ReflectionTestUtils.setField(fetcher, "mapper", new ObjectMapper());
        fetcher.setVertx(vertx);
        return fetcher;
    }
}
