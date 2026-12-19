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
import static org.assertj.core.api.Assertions.catchThrowable;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.tomakehurst.wiremock.client.ResponseDefinitionBuilder;
import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import io.gravitee.fetcher.api.FetcherException;
import io.gravitee.fetcher.api.ResourceNotFoundException;
import io.vertx.core.Vertx;
import io.vertx.core.net.NetServer;
import java.lang.reflect.Field;
import java.net.InetAddress;
import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.test.util.ReflectionTestUtils;

class GitHubFetcher_HttpClientTest {

    @RegisterExtension
    static WireMockExtension wiremock = WireMockExtension.newInstance().options(wireMockConfig().dynamicPort()).build();

    @RegisterExtension
    static WireMockExtension otherOrigin = WireMockExtension.newInstance().options(wireMockConfig().dynamicPort()).build();

    private static final String FILE_PATH = "/repos/owner/myrepo/contents/path/to/file?ref=sha1";
    private static final String MOVED_PATH = "/repos/owner/myrepo/contents/moved?ref=sha1";

    private Vertx vertx;

    @BeforeEach
    void setUp() throws Exception {
        clearCachedHttpClients();
        vertx = Vertx.vertx();
        wiremock.stubFor(
            get(urlEqualTo("/repos/owner/myrepo/contents/path/to/file?ref=sha1")).willReturn(
                aResponse().withStatus(200).withBody("{\"content\": \"b2s=\"}")
            )
        );
        wiremock.stubFor(
            get(urlEqualTo("/repos/owner/myrepo/git/trees/sha1?recursive=1")).willReturn(
                aResponse().withStatus(200).withBody("{\"truncated\": false, \"tree\": []}")
            )
        );
        wiremock.stubFor(get(urlEqualTo("/repos/owner/myrepo/contents/missing?ref=sha1")).willReturn(aResponse().withStatus(404)));
    }

    @AfterEach
    void tearDown() throws Exception {
        vertx.close().toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
    }

    @Test
    void should_reuse_one_http_client_across_fetches() throws Exception {
        for (int i = 0; i < 10; i++) {
            fetcher("/path/to/file", 10_000).fetch();
            fetcher("/path/to/file", 10_000).files();
            assertThatThrownBy(fetcher("/missing", 10_000)::fetch).isInstanceOf(FetcherException.class);
        }

        assertThat(registeredHttpClients()).isEqualTo(1);
    }

    @Test
    void should_not_share_a_client_between_fetches_with_and_without_system_proxy() throws Exception {
        fetcher("/path/to/file", 10_000).fetch();

        GitHubFetcher proxied = fetcher("/path/to/file", 10_000);
        ((GitHubFetcherConfiguration) proxied.getConfiguration()).setUseSystemProxy(true);
        ReflectionTestUtils.setField(proxied, "httpClientProxyType", "HTTP");
        ReflectionTestUtils.setField(proxied, "httpClientProxyHttpHost", "localhost");
        // Nothing listens there: the fetch fails, but only after its client has been built.
        ReflectionTestUtils.setField(proxied, "httpClientProxyHttpPort", 1);
        assertThatThrownBy(proxied::fetch).isInstanceOf(FetcherException.class);

        assertThat(registeredHttpClients()).isEqualTo(2);
    }

    @Test
    void should_not_share_a_client_between_fetches_with_different_timeouts() throws Exception {
        fetcher("/path/to/file", 10_000).fetch();
        fetcher("/path/to/file", 5_000).fetch();

        assertThat(registeredHttpClients()).isEqualTo(2);
    }

    @Test
    @Timeout(value = 10, unit = TimeUnit.SECONDS)
    void should_use_https_proxy_and_port_for_an_upper_case_https_scheme() throws Exception {
        CompletableFuture<String> proxyRequestLine = new CompletableFuture<>();
        NetServer httpsProxy = vertx
            .createNetServer()
            .connectHandler(socket ->
                socket.handler(buffer -> {
                    proxyRequestLine.complete(buffer.toString().lines().findFirst().orElse(""));
                    socket.close();
                })
            )
            .listen(0)
            .toCompletionStage()
            .toCompletableFuture()
            .get(10, TimeUnit.SECONDS);

        GitHubFetcher fetcher = fetcher("/path/to/file", 5_000);
        GitHubFetcherConfiguration config = (GitHubFetcherConfiguration) fetcher.getConfiguration();
        config.setGithubUrl("HTTPS://gravitee.invalid");
        config.setUseSystemProxy(true);
        ReflectionTestUtils.setField(fetcher, "httpClientProxyType", "HTTP");
        ReflectionTestUtils.setField(fetcher, "httpClientProxyHttpHost", "localhost");
        // Nothing listens there: picking the HTTP proxy fails without reaching the HTTPS one.
        ReflectionTestUtils.setField(fetcher, "httpClientProxyHttpPort", 1);
        ReflectionTestUtils.setField(fetcher, "httpClientProxyHttpsHost", "localhost");
        ReflectionTestUtils.setField(fetcher, "httpClientProxyHttpsPort", httpsProxy.actualPort());

        assertThatThrownBy(fetcher::fetch).isInstanceOf(FetcherException.class);
        assertThat(proxyRequestLine.get(5, TimeUnit.SECONDS)).startsWith("CONNECT gravitee.invalid:443 ");
    }

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void should_release_the_connection_of_a_404_response_without_waiting_for_its_body() throws Exception {
        should_release_the_connection_of_a_non_200_response_without_waiting_for_its_body(404);
    }

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void should_release_the_connection_of_a_500_response_without_waiting_for_its_body() throws Exception {
        should_release_the_connection_of_a_non_200_response_without_waiting_for_its_body(500);
    }

    private void should_release_the_connection_of_a_non_200_response_without_waiting_for_its_body(int status) throws Exception {
        wiremock.stubFor(
            get(urlEqualTo("/repos/owner/myrepo/contents/slow-error?ref=sha1")).willReturn(
                aResponse().withStatus(status).withBody("x".repeat(200_000)).withChunkedDribbleDelay(100, 20_000)
            )
        );

        // Enough failures to take every connection of the pool if their bodies kept them busy.
        for (int i = 0; i < 20; i++) {
            assertThatThrownBy(fetcher("/slow-error", 3_000)::fetch).isInstanceOf(FetcherException.class);
        }

        assertThat(fetcher("/path/to/file", 3_000).fetch().getContent()).isNotNull();
    }

    @Test
    void should_follow_a_same_origin_redirect_with_its_credentials() throws Exception {
        wiremock.stubFor(get(urlEqualTo(FILE_PATH)).willReturn(redirectTo(wiremock.baseUrl() + MOVED_PATH)));
        wiremock.stubFor(get(urlEqualTo(MOVED_PATH)).willReturn(aResponse().withStatus(200).withBody("{\"content\": \"bW92ZWQ=\"}")));
        GitHubFetcher fetcher = fetcherWithCredentials();

        assertThat(new String(fetcher.fetch().getContent().readAllBytes())).isEqualTo("moved");
        wiremock.verify(getRequestedFor(urlEqualTo(MOVED_PATH)).withHeader("Authorization", matching("Basic .+")));
    }

    @Test
    void should_not_follow_a_redirect_to_another_host() {
        URI base = URI.create(wiremock.baseUrl());
        String otherHost = "127.0.0.1".equals(base.getHost()) ? "localhost" : "127.0.0.1";
        wiremock.stubFor(get(urlEqualTo("/other-host")).willReturn(aResponse().withStatus(200).withBody("followed")));
        wiremock.stubFor(
            get(urlEqualTo(FILE_PATH)).willReturn(redirectTo(base.getScheme() + "://" + otherHost + ":" + base.getPort() + "/other-host"))
        );

        assertThatThrownBy(fetcher("/path/to/file", 10_000)::fetch)
            .isInstanceOf(FetcherException.class)
            .hasMessage("Unable to fetch GitHub content");
        wiremock.verify(1, getRequestedFor(urlEqualTo(FILE_PATH)));
        wiremock.verify(0, getRequestedFor(urlEqualTo("/other-host")));
    }

    @Test
    void should_refuse_a_github_url_outside_the_allowed_hosts() {
        GitHubFetcher fetcher = fetcher("/path/to/file", 10_000);
        ReflectionTestUtils.setField(fetcher, "allowedUrlPrefixes", List.of("https://api.github.com"));

        assertThatThrownBy(fetcher::fetch).isInstanceOf(FetcherException.class).hasMessage("The GitHub URL is not allowed");
        wiremock.verify(0, anyRequestedFor(anyUrl()));
    }

    @Test
    void should_read_the_allow_list_from_the_environment() {
        GitHubFetcher fetcher = fetcher("/path/to/file", 10_000);
        MockEnvironment environment = new MockEnvironment();
        environment.setProperty("imports.whitelist[0]", "https://api.github.com");
        ReflectionTestUtils.setField(fetcher, "environment", environment);

        assertThatThrownBy(fetcher::fetch).isInstanceOf(FetcherException.class).hasMessage("The GitHub URL is not allowed");
        wiremock.verify(0, anyRequestedFor(anyUrl()));
    }

    @Test
    void should_refuse_a_private_address_when_private_addresses_are_refused() {
        GitHubFetcher fetcher = fetcher("/path/to/file", 10_000);
        ReflectionTestUtils.setField(fetcher, "allowFromPrivate", false);

        assertThatThrownBy(fetcher::fetch)
            .isInstanceOf(FetcherException.class)
            .hasMessage("Unable to fetch GitHub content")
            .cause()
            .hasMessage("The GitHub URL is not allowed");
        wiremock.verify(0, anyRequestedFor(anyUrl()));
    }

    @Test
    void should_fetch_an_allow_listed_private_address_when_private_addresses_are_refused() throws Exception {
        GitHubFetcher fetcher = fetcher("/path/to/file", 10_000);
        ReflectionTestUtils.setField(fetcher, "allowFromPrivate", false);
        ReflectionTestUtils.setField(fetcher, "allowedUrlPrefixes", List.of(wiremock.baseUrl()));

        assertThat(new String(fetcher.fetch().getContent().readAllBytes())).isEqualTo("ok");
    }

    @Test
    void should_not_forward_credentials_on_redirect() {
        otherOrigin.stubFor(get(anyUrl()).willReturn(aResponse().withStatus(200).withBody("other-origin")));
        wiremock.stubFor(get(urlEqualTo(FILE_PATH)).willReturn(redirectTo(otherOrigin.baseUrl() + "/other-origin")));

        assertThatThrownBy(fetcherWithCredentials()::fetch).isInstanceOf(FetcherException.class);
        otherOrigin.verify(0, anyRequestedFor(anyUrl()).withHeader("Authorization", matching(".*")));
        otherOrigin.verify(0, anyRequestedFor(anyUrl()));
    }

    @Test
    void should_not_follow_a_redirect_that_changes_the_scheme() {
        URI base = URI.create(wiremock.baseUrl());
        String otherScheme = "https://" + base.getHost() + ":" + base.getPort() + MOVED_PATH;
        wiremock.stubFor(get(urlEqualTo(MOVED_PATH)).willReturn(aResponse().withStatus(200).withBody("clear text")));
        wiremock.stubFor(get(urlEqualTo(FILE_PATH)).willReturn(redirectTo(otherScheme)));

        assertThatThrownBy(fetcherWithCredentials()::fetch)
            .isInstanceOf(FetcherException.class)
            .hasMessage("Unable to fetch GitHub content");
        wiremock.verify(1, getRequestedFor(urlEqualTo(FILE_PATH)));
        wiremock.verify(0, getRequestedFor(urlEqualTo(MOVED_PATH)));
    }

    @Test
    void should_reject_query_in_base_url() {
        GitHubFetcher fetcher = fetcher("/path/to/file", 10_000);
        ((GitHubFetcherConfiguration) fetcher.getConfiguration()).setGithubUrl(wiremock.baseUrl() + "?x=");

        assertThatThrownBy(fetcher::fetch).isInstanceOf(FetcherException.class);
        wiremock.verify(0, anyRequestedFor(anyUrl()));
    }

    @Test
    void should_reject_fragment_in_base_url() {
        GitHubFetcher fetcher = fetcher("/path/to/file", 10_000);
        ((GitHubFetcherConfiguration) fetcher.getConfiguration()).setGithubUrl(wiremock.baseUrl() + "#fragment");

        assertThatThrownBy(fetcher::fetch).isInstanceOf(FetcherException.class);
        wiremock.verify(0, anyRequestedFor(anyUrl()));
    }

    @Test
    void should_refuse_dot_segments_in_the_base_url_path() {
        for (String path : List.of("/api/./v3", "/api/../v3", "/../v3")) {
            GitHubFetcher fetcher = fetcher("/path/to/file", 10_000);
            ((GitHubFetcherConfiguration) fetcher.getConfiguration()).setGithubUrl(wiremock.baseUrl() + path);

            assertThatThrownBy(fetcher::fetch)
                .as(path)
                .isInstanceOf(FetcherException.class)
                .hasMessage("The GitHub URL must not contain '.' or '..' path segments");
        }
        wiremock.verify(0, anyRequestedFor(anyUrl()));
    }

    @Test
    void should_refuse_a_carrier_grade_nat_address_when_private_addresses_are_refused() {
        GitHubFetcher fetcher = fetcher("/path/to/file", 10_000, host -> InetAddress.getByName("100.100.100.200"));
        ReflectionTestUtils.setField(fetcher, "allowFromPrivate", false);
        ((GitHubFetcherConfiguration) fetcher.getConfiguration()).setGithubUrl("http://cgnat.invalid:" + wiremock.getPort());

        assertThatThrownBy(fetcher::fetch)
            .isInstanceOf(FetcherException.class)
            .hasMessage("Unable to fetch GitHub content")
            .cause()
            .hasMessage("The GitHub URL is not allowed");
        wiremock.verify(0, anyRequestedFor(anyUrl()));
    }

    @Test
    void should_connect_to_the_address_that_was_checked() throws Exception {
        AtomicInteger lookups = new AtomicInteger();
        GitHubFetcher fetcher = fetcher("/path/to/file", 10_000, host -> {
            if (lookups.incrementAndGet() > 1) {
                throw new java.net.UnknownHostException(host);
            }
            return InetAddress.getByName("127.0.0.1");
        });
        ((GitHubFetcherConfiguration) fetcher.getConfiguration()).setGithubUrl("http://pinned.invalid:" + wiremock.getPort());

        assertThat(new String(fetcher.fetch().getContent().readAllBytes())).isEqualTo("ok");
        assertThat(lookups).hasValue(1);
        wiremock.verify(getRequestedFor(urlEqualTo(FILE_PATH)));
    }

    @Test
    void should_not_expose_remote_status_line_in_error() {
        wiremock.stubFor(get(urlEqualTo(FILE_PATH)).willReturn(aResponse().withStatus(418).withStatusMessage("service ready")));

        Throwable thrown = catchThrowable(fetcher("/path/to/file", 10_000)::fetch);

        assertThat(thrown).isInstanceOf(FetcherException.class).isNotInstanceOf(ResourceNotFoundException.class);
        assertThat(thrown.getMessage()).doesNotContain("service ready").doesNotContain("418");
        if (thrown.getCause() != null) {
            assertThat(thrown.getCause().getMessage()).doesNotContain("service ready").doesNotContain("418");
        }
    }

    @Test
    void should_apply_the_same_checks_to_the_large_file_fetch() throws Exception {
        AtomicInteger lookups = new AtomicInteger();
        wiremock.stubFor(
            get(urlEqualTo(FILE_PATH))
                .withHeader("Accept", equalTo("application/vnd.github.v3+json"))
                .willReturn(aResponse().withStatus(200).withBody("{\"content\": \"\", \"encoding\": \"none\"}"))
        );
        wiremock.stubFor(
            get(urlEqualTo(FILE_PATH))
                .withHeader("Accept", equalTo("application/vnd.github.v3.raw"))
                .willReturn(aResponse().withStatus(200).withBody("raw-bytes"))
        );
        GitHubFetcher fetcher = fetcher("/path/to/file", 10_000, host -> {
            if (lookups.incrementAndGet() > 1) {
                throw new java.net.UnknownHostException(host);
            }
            return InetAddress.getByName("127.0.0.1");
        });
        ((GitHubFetcherConfiguration) fetcher.getConfiguration()).setGithubUrl("http://pinned.invalid:" + wiremock.getPort());

        assertThat(new String(fetcher.fetch().getContent().readAllBytes())).isEqualTo("raw-bytes");
        assertThat(lookups).hasValue(1);

        wiremock.stubFor(
            get(urlEqualTo(FILE_PATH))
                .withHeader("Accept", equalTo("application/vnd.github.v3.raw"))
                .willReturn(redirectTo(otherOrigin.baseUrl() + "/other-origin"))
        );
        otherOrigin.stubFor(get(anyUrl()).willReturn(aResponse().withStatus(200).withBody("elsewhere")));
        GitHubFetcher redirected = fetcher("/path/to/file", 10_000);

        assertThatThrownBy(redirected::fetch).isInstanceOf(FetcherException.class);
        otherOrigin.verify(0, anyRequestedFor(anyUrl()));
    }

    @Test
    void should_refuse_dot_segments_in_the_repository_fields() {
        String[][] cases = {
            { "..", "myrepo", "sha1", "/path/to/file" },
            { "owner", ".", "sha1", "/path/to/file" },
            { "owner", "myrepo", "../sha1", "/path/to/file" },
            { "owner", "myrepo", "sha1", "/docs/../../secret" },
        };
        for (String[] fields : cases) {
            GitHubFetcher fetcher = fetcher(fields[3], 10_000);
            GitHubFetcherConfiguration config = (GitHubFetcherConfiguration) fetcher.getConfiguration();
            config.setOwner(fields[0]);
            config.setRepository(fields[1]);
            config.setBranchOrTag(fields[2]);

            assertThatThrownBy(fetcher::fetch).as(String.join(",", fields)).isInstanceOf(FetcherException.class);
        }
        wiremock.verify(0, anyRequestedFor(anyUrl()));
    }

    /**
     * Clients are retained in the static cache keyed by options, so counting that map shows whether fetches
     * reuse one client or open another for a different timeout or proxy.
     */
    private long registeredHttpClients() throws Exception {
        return cachedHttpClients().size();
    }

    private static void clearCachedHttpClients() throws Exception {
        cachedHttpClients().clear();
    }

    @SuppressWarnings("unchecked")
    private static Map<?, ?> cachedHttpClients() throws Exception {
        Field clients = GitHubFetcher.class.getDeclaredField("CLIENTS");
        clients.setAccessible(true);
        return (Map<?, ?>) clients.get(null);
    }

    private static ResponseDefinitionBuilder redirectTo(String location) {
        return aResponse().withStatus(302).withHeader("Location", location);
    }

    private GitHubFetcher fetcherWithCredentials() {
        GitHubFetcher fetcher = fetcher("/path/to/file", 10_000);
        return withCredentials(fetcher);
    }

    private GitHubFetcher withCredentials(GitHubFetcher fetcher) {
        GitHubFetcherConfiguration config = (GitHubFetcherConfiguration) fetcher.getConfiguration();
        config.setUsername("user");
        config.setPersonalAccessToken("token");
        return fetcher;
    }

    private GitHubFetcher fetcher(String filepath, int timeoutMs) {
        return fetcher(filepath, timeoutMs, null);
    }

    private GitHubFetcher fetcher(String filepath, int timeoutMs, GitHubFetcher.HostResolver hostResolver) {
        GitHubFetcherConfiguration config = new GitHubFetcherConfiguration();
        config.setOwner("owner");
        config.setRepository("myrepo");
        config.setFilepath(filepath);
        config.setGithubUrl(wiremock.baseUrl());
        config.setBranchOrTag("sha1");
        GitHubFetcher fetcher = hostResolver == null ? new GitHubFetcher(config) : new GitHubFetcher(config, hostResolver);
        ReflectionTestUtils.setField(fetcher, "httpClientTimeout", timeoutMs);
        ReflectionTestUtils.setField(fetcher, "mapper", new ObjectMapper());
        fetcher.setVertx(vertx);
        return fetcher;
    }
}
