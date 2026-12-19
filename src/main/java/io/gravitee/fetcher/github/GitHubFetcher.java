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

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import io.gravitee.common.http.HttpStatusCode;
import io.gravitee.common.utils.UUID;
import io.gravitee.fetcher.api.*;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.*;
import io.vertx.core.net.ProxyOptions;
import io.vertx.core.net.ProxyType;
import io.vertx.core.net.SocketAddress;
import java.io.ByteArrayInputStream;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.env.Environment;
import org.springframework.scheduling.support.CronExpression;
import org.springframework.util.StringUtils;

/**
 * @author Nicolas GERAUD (nicolas.geraud at graviteesource.com)
 * @author GraviteeSource Team
 */
public class GitHubFetcher implements FilesFetcher {

    private static final Logger logger = LoggerFactory.getLogger(GitHubFetcher.class);
    private static final String HTTPS_SCHEME = "https";
    private static final String VERSION_HEADER = "application/vnd.github.v3+json";
    // GitHub leaves "content" empty with encoding "none" above 1 MB; the raw media type serves files up to 100 MB.
    private static final String RAW_HEADER = "application/vnd.github.v3.raw";

    private static final Set<String> HTTP_SCHEMES = Set.of("http", HTTPS_SCHEME);

    private static final Set<Integer> REDIRECT_STATUSES = Set.of(301, 302, 303, 307, 308);

    private static final int MAX_REDIRECTS = 3;

    /**
     * Vert.x holds on to every client it creates until the Vert.x instance itself is closed, so a client per call
     * would accumulate for as long as the node runs. A fetcher is instantiated per fetch, hence a static cache keyed
     * by everything that shapes the client options.
     */
    private static final Map<ClientKey, HttpClient> CLIENTS = new ConcurrentHashMap<>();

    // Shared by every fetch of the node: a single connection would serialise them.
    private static final int MAX_CONNECTIONS = 20;

    private GitHubFetcherConfiguration gitHubFetcherConfiguration;

    @Autowired
    private Vertx vertx;

    @Autowired
    private ObjectMapper mapper;

    /** Present when the fetcher runs inside the Management API, which owns imports.whitelist. */
    @Autowired(required = false)
    private Environment environment;

    /**
     * Set directly in tests. Production reads imports.whitelist from the environment when this stays null.
     */
    private List<String> allowedUrlPrefixes;

    /**
     * Same switch as the import rules. Private addresses stay reachable until an operator turns it off,
     * because internal GitHub Enterprise hosts are a supported configuration.
     */
    @Value("${imports.allow-from-private:true}")
    private boolean allowFromPrivate = true;

    /** One resolution per host for this fetch, so a later request cannot see a different answer. */
    private final Map<String, InetAddress> resolvedHosts = new HashMap<>();

    private final HostResolver hostResolver;

    @Value("${httpClient.timeout:10000}")
    private int httpClientTimeout;

    @Value("${httpClient.proxy.type:HTTP}")
    private String httpClientProxyType;

    @Value("${httpClient.proxy.http.host:#{systemProperties['http.proxyHost'] ?: 'localhost'}}")
    private String httpClientProxyHttpHost;

    @Value("${httpClient.proxy.http.port:#{systemProperties['http.proxyPort'] ?: 3128}}")
    private int httpClientProxyHttpPort;

    @Value("${httpClient.proxy.http.username:#{null}}")
    private String httpClientProxyHttpUsername;

    @Value("${httpClient.proxy.http.password:#{null}}")
    private String httpClientProxyHttpPassword;

    @Value("${httpClient.proxy.https.host:#{systemProperties['https.proxyHost'] ?: 'localhost'}}")
    private String httpClientProxyHttpsHost;

    @Value("${httpClient.proxy.https.port:#{systemProperties['https.proxyPort'] ?: 3128}}")
    private int httpClientProxyHttpsPort;

    @Value("${httpClient.proxy.https.username:#{null}}")
    private String httpClientProxyHttpsUsername;

    @Value("${httpClient.proxy.https.password:#{null}}")
    private String httpClientProxyHttpsPassword;

    public GitHubFetcher(GitHubFetcherConfiguration cfg) {
        this(cfg, GitHubFetcher::firstResolvedAddress);
    }

    GitHubFetcher(GitHubFetcherConfiguration cfg, HostResolver hostResolver) {
        this.gitHubFetcherConfiguration = cfg;
        this.hostResolver = hostResolver;
    }

    @Override
    public FetcherConfiguration getConfiguration() {
        return this.gitHubFetcherConfiguration;
    }

    @Override
    public Resource fetch() throws FetcherException {
        checkRequiredFields(true);
        URI fetchUri = buildContentUri();
        JsonNode jsonNode = this.request(fetchUri);

        final Resource resource = new Resource();
        if (jsonNode != null) {
            final Map<String, Object> metadata = mapper.convertValue(jsonNode, Map.class);
            final Object content = metadata.remove("content");
            if ("none".equals(metadata.get("encoding"))) {
                // The raw download is the same URL through the same client: a second stack would skip the checks above.
                resource.setContent(new ByteArrayInputStream(this.requestBytes(fetchUri, RAW_HEADER).getBytes()));
            } else if (content != null) {
                final String contentAsBase64 = String.valueOf(content).replaceAll("\\n", "");
                byte[] decodedContent = Base64.getDecoder().decode(contentAsBase64);
                resource.setContent(new ByteArrayInputStream(decodedContent));
            }
            final Object htmlUrl = metadata.get("html_url");
            if (htmlUrl != null) {
                metadata.put(EDIT_URL_PROPERTY_KEY, String.valueOf(htmlUrl).replace("blob", "edit"));
            }
            metadata.put(PROVIDER_NAME_PROPERTY_KEY, "GitHub");
            resource.setMetadata(metadata);
        }
        return resource;
    }

    @Override
    public String[] files() throws FetcherException {
        checkRequiredFields(false);
        if ((gitHubFetcherConfiguration.getFilepath() == null || gitHubFetcherConfiguration.getFilepath().isEmpty())) {
            gitHubFetcherConfiguration.setFilepath("/");
        }
        JsonNode jsonNode = this.request(buildTreeUri());
        List<String> result = new ArrayList<>();
        if (jsonNode != null) {
            JsonNode truncated = jsonNode.get("truncated");
            if (truncated != null && !truncated.asBoolean(false)) {
                JsonNode rawTree = jsonNode.get("tree");
                if (rawTree != null && rawTree.isArray()) {
                    String filepath = decodeIfEncoded(normalizeFilepath(gitHubFetcherConfiguration.getFilepath()));
                    ArrayNode tree = (ArrayNode) rawTree;
                    Iterator<JsonNode> elements = tree.elements();
                    while (elements.hasNext()) {
                        JsonNode elt = elements.next();
                        String type = elt.get("type").asText();
                        String path = elt.get("path").asText();
                        if ("blob".equals(type) && (filepath.isEmpty() || path.startsWith(filepath))) {
                            int lastIndexOfDot = path.lastIndexOf('.');
                            if (lastIndexOfDot > 0) {
                                result.add("/" + path);
                            }
                        }
                    }
                }
            } else {
                throw new FetcherException("Too many tree elements to retrieve.", null);
            }
        }
        return result.toArray(new String[0]);
    }

    private void checkRequiredFields(boolean checkFilepath) throws FetcherException {
        if (
            gitHubFetcherConfiguration.getGithubUrl() == null ||
            gitHubFetcherConfiguration.getGithubUrl().isEmpty() ||
            gitHubFetcherConfiguration.getOwner() == null ||
            gitHubFetcherConfiguration.getOwner().isEmpty() ||
            gitHubFetcherConfiguration.getRepository() == null ||
            gitHubFetcherConfiguration.getRepository().isEmpty() ||
            (gitHubFetcherConfiguration.isAutoFetch() &&
                (gitHubFetcherConfiguration.getFetchCron() == null || gitHubFetcherConfiguration.getFetchCron().isEmpty())) ||
            (checkFilepath && (gitHubFetcherConfiguration.getFilepath() == null || gitHubFetcherConfiguration.getFilepath().isEmpty()))
        ) {
            throw new FetcherException("Some required configuration attributes are missing.", null);
        }

        if (gitHubFetcherConfiguration.isAutoFetch()) {
            try {
                CronExpression.parse(gitHubFetcherConfiguration.getFetchCron());
            } catch (IllegalArgumentException e) {
                throw new FetcherException("Cron expression is invalid", e);
            }
        }
    }

    private URI buildContentUri() throws FetcherException {
        String ref = gitHubFetcherConfiguration.getBranchOrTag();
        String query = ref == null || ref.isBlank() ? null : "ref=" + encodeSegments(ref.trim());
        return buildApiUri(
            "/repos/" +
                encodeSegment(gitHubFetcherConfiguration.getOwner().trim()) +
                "/" +
                encodeSegment(gitHubFetcherConfiguration.getRepository().trim()) +
                "/contents/" +
                encodeSegments(normalizeFilepath(gitHubFetcherConfiguration.getFilepath())),
            query
        );
    }

    private URI buildTreeUri() throws FetcherException {
        String ref = gitHubFetcherConfiguration.getBranchOrTag();
        String treeRef = ref == null || ref.isBlank() ? "master" : ref.trim();
        return buildApiUri(
            "/repos/" +
                encodeSegment(gitHubFetcherConfiguration.getOwner().trim()) +
                "/" +
                encodeSegment(gitHubFetcherConfiguration.getRepository().trim()) +
                "/git/trees/" +
                encodeSegments(treeRef),
            "recursive=1"
        );
    }

    /**
     * Only the path of the request is chosen here: a query or a fragment in the base URL would swallow the path this
     * fetcher appends, and user info would send credentials of the caller's choosing.
     */
    private static URI parseBaseUrl(String githubUrl) throws FetcherException {
        final URI base;
        try {
            base = new URI(githubUrl.trim());
        } catch (URISyntaxException e) {
            throw new FetcherException("The GitHub URL is invalid", null);
        }
        if (base.getScheme() == null || !HTTP_SCHEMES.contains(base.getScheme().toLowerCase(Locale.ROOT)) || base.getHost() == null) {
            throw new FetcherException("The GitHub URL must be an http or https URL with a host", null);
        }
        if (base.getRawQuery() != null || base.getRawFragment() != null || base.getRawUserInfo() != null) {
            throw new FetcherException("The GitHub URL must not contain user info, a query or a fragment", null);
        }
        String path = base.getRawPath();
        if (path != null) {
            for (String segment : path.split("/")) {
                if (segment.equals(".") || segment.equals("..")) {
                    throw new FetcherException("The GitHub URL must not contain '.' or '..' path segments", null);
                }
            }
        }
        return base;
    }

    private URI buildApiUri(String pathSuffix, String query) throws FetcherException {
        URI base = parseBaseUrl(gitHubFetcherConfiguration.getGithubUrl());
        String basePath = base.getRawPath() == null ? "" : base.getRawPath().replaceAll("/+$", "");
        String url = base.getScheme().toLowerCase(Locale.ROOT) + "://" + base.getRawAuthority() + basePath + pathSuffix;
        if (query != null) {
            url += "?" + query;
        }
        URI built = URI.create(url);
        checkAllowed(built);
        return built;
    }

    /** A '/' in the value stays a path separator, as in a branch named release/1.0 or a file path. */
    private static String encodeSegments(String value) throws FetcherException {
        StringJoiner path = new StringJoiner("/");
        for (String segment : decodeIfEncoded(value.trim()).split("/")) {
            if (!segment.isEmpty()) {
                path.add(encodeSegment(segment));
            }
        }
        return path.toString();
    }

    /** Stored values from before this encoding may already be percent-encoded. */
    private static String decodeIfEncoded(String value) {
        try {
            return StringUtils.uriDecode(value, StandardCharsets.UTF_8);
        } catch (IllegalArgumentException e) {
            return value;
        }
    }

    private static String encodeSegment(String segment) throws FetcherException {
        if (segment.isBlank() || segment.equals(".") || segment.equals("..")) {
            throw new FetcherException("The repository, branch and file path must not contain empty, '.' or '..' segments", null);
        }
        StringBuilder encoded = new StringBuilder();
        for (byte b : segment.getBytes(StandardCharsets.UTF_8)) {
            char c = (char) (b & 0xFF);
            if ((c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || "-._~".indexOf(c) >= 0) {
                encoded.append(c);
            } else {
                encoded.append('%').append(String.format("%02X", b & 0xFF));
            }
        }
        return encoded.toString();
    }

    /**
     * imports.whitelist, when set, is the only set of destinations accepted. An empty list does not add a host
     * restriction: the configured URL is the one the Management API already accepted.
     */
    private void checkAllowed(URI uri) throws FetcherException {
        if (allowedUrlPrefixes().isEmpty() || isAllowListed(uri)) {
            return;
        }
        logger.warn("GitHub fetch refused a URL outside the allowed hosts");
        throw new FetcherException("The GitHub URL is not allowed", null);
    }

    private boolean isAllowListed(URI uri) {
        List<String> prefixes = allowedUrlPrefixes();
        if (prefixes.isEmpty()) {
            return false;
        }
        String url = uri.toString();
        return prefixes
            .stream()
            .filter(prefix -> prefix != null && !prefix.isBlank())
            .anyMatch(prefix -> prefix.endsWith("/") ? url.startsWith(prefix) : url.equals(prefix) || url.startsWith(prefix + "/"));
    }

    private List<String> allowedUrlPrefixes() {
        if (allowedUrlPrefixes != null) {
            return allowedUrlPrefixes;
        }
        if (environment == null) {
            return List.of();
        }
        List<String> prefixes = new ArrayList<>();
        for (int i = 0; ; i++) {
            String prefix = environment.getProperty("imports.whitelist[" + i + "]");
            if (prefix == null) {
                return prefixes;
            }
            prefixes.add(prefix);
        }
    }

    /** Accepts both filepath forms (with or without leading slash); never persisted back to the configuration. */
    private static String normalizeFilepath(String filepath) {
        return filepath == null ? "" : filepath.trim().replaceAll("^/+", "");
    }

    private JsonNode request(URI uri) throws FetcherException {
        Buffer buffer = requestBytes(uri, VERSION_HEADER);
        if (buffer == null || buffer.length() == 0) {
            logger.warn("Something goes wrong, GitHub responds with a status 200 but the content is empty.");
            return null;
        }

        try {
            return new ObjectMapper().readTree(buffer.getBytes());
        } catch (Exception ex) {
            logger.error("Unable to fetch GitHub content from {}", uri, ex);
            throw new FetcherException("Unable to fetch GitHub content", ex);
        }
    }

    private Buffer requestBytes(URI uri, String accept) throws FetcherException {
        try {
            return fetchContent(uri, accept).join();
        } catch (Exception ex) {
            Throwable cause = ex instanceof CompletionException && ex.getCause() != null ? ex.getCause() : ex;
            if (cause instanceof ResourceNotFoundException notFound) {
                throw notFound;
            }
            logger.error("Unable to fetch GitHub content from {}", uri, cause);
            throw new FetcherException("Unable to fetch GitHub content", cause);
        }
    }

    private CompletableFuture<Buffer> fetchContent(URI requestUri, String accept) throws Exception {
        boolean ssl = HTTPS_SCHEME.equals(requestUri.getScheme());

        Proxy proxy = null;
        if (gitHubFetcherConfiguration.isUseSystemProxy()) {
            proxy = ssl
                ? new Proxy(
                    httpClientProxyType,
                    httpClientProxyHttpsHost,
                    httpClientProxyHttpsPort,
                    httpClientProxyHttpsUsername,
                    httpClientProxyHttpsPassword
                )
                : new Proxy(
                    httpClientProxyType,
                    httpClientProxyHttpHost,
                    httpClientProxyHttpPort,
                    httpClientProxyHttpUsername,
                    httpClientProxyHttpPassword
                );
        }

        final HttpClient httpClient = CLIENTS.computeIfAbsent(
            new ClientKey(vertx, ssl, httpClientTimeout, proxy),
            GitHubFetcher::buildHttpClient
        );

        return get(httpClient, requestUri, origin(requestUri), accept, 0).toCompletionStage().toCompletableFuture();
    }

    /**
     * Redirects are followed here rather than by the client, which would carry the Authorization header to any host,
     * port or scheme. Only the origin of the configured URL is trusted: it is the one the Management API checked.
     */
    private Future<Buffer> get(HttpClient httpClient, URI uri, Origin origin, String accept, int redirects) {
        final InetAddress pinned;
        try {
            // With a proxy, name resolution belongs to that proxy, so the checked address cannot be pinned.
            pinned = gitHubFetcherConfiguration.isUseSystemProxy() ? null : resolveChecked(uri);
        } catch (FetcherException ex) {
            return Future.failedFuture(ex);
        }
        final RequestOptions reqOptions = requestOptions(uri, accept, pinned);
        return httpClient
            .request(reqOptions)
            .compose(HttpClientRequest::send)
            .compose(response -> {
                if (!REDIRECT_STATUSES.contains(response.statusCode())) {
                    return handleResponse(uri, response);
                }
                response.request().reset();
                return redirectTarget(uri, response, origin, redirects).compose(target ->
                    get(httpClient, target, origin, accept, redirects + 1)
                );
            });
    }

    private RequestOptions requestOptions(URI uri, String accept, InetAddress pinned) {
        final RequestOptions reqOptions = new RequestOptions()
            .setMethod(HttpMethod.GET)
            .setPort(origin(uri).port())
            .setHost(uri.getHost())
            .setURI(uri.getRawPath() + (uri.getRawQuery() == null ? "" : "?" + uri.getRawQuery()))
            .putHeader(io.gravitee.common.http.HttpHeaders.USER_AGENT, gitHubFetcherConfiguration.getOwner())
            .putHeader("X-Gravitee-Request-Id", UUID.toString(UUID.random()))
            .putHeader("Accept", accept)
            .setTimeout(httpClientTimeout)
            .setFollowRedirects(false);

        if (pinned != null) {
            // Connect to the address that was checked. The host stays the name, for the Host header and for SNI.
            reqOptions.setServer(SocketAddress.inetSocketAddress(origin(uri).port(), pinned.getHostAddress()));
        }

        if (
            gitHubFetcherConfiguration.getUsername() != null &&
            !gitHubFetcherConfiguration.getUsername().trim().isEmpty() &&
            gitHubFetcherConfiguration.getPersonalAccessToken() != null &&
            !gitHubFetcherConfiguration.getPersonalAccessToken().trim().isEmpty()
        ) {
            String auth = gitHubFetcherConfiguration.getUsername() + ":" + gitHubFetcherConfiguration.getPersonalAccessToken();
            reqOptions.putHeader("Authorization", "Basic " + Base64.getEncoder().encodeToString(auth.getBytes(StandardCharsets.UTF_8)));
        }
        return reqOptions;
    }

    private Future<URI> redirectTarget(URI uri, HttpClientResponse response, Origin configuredOrigin, int redirects) {
        String location = response.getHeader(HttpHeaders.LOCATION);
        if (location == null) {
            logger.warn("GitHub fetch of {} answered {} without a Location header", uri, response.statusCode());
            return Future.failedFuture(new FetcherException("GitHub answered with a redirect that cannot be followed", null));
        }
        if (redirects >= MAX_REDIRECTS) {
            logger.warn("GitHub fetch of {} stopped after {} redirects", uri, redirects);
            return Future.failedFuture(new FetcherException("GitHub answered with too many redirects", null));
        }
        final URI target;
        try {
            target = uri.resolve(new URI(location));
        } catch (URISyntaxException | IllegalArgumentException e) {
            logger.warn("GitHub fetch of {} redirected to an invalid location {}", uri, location);
            return Future.failedFuture(new FetcherException("GitHub answered with a redirect that cannot be followed", null));
        }
        try {
            if (target.getRawUserInfo() != null || !configuredOrigin.equals(origin(target))) {
                logger.warn("GitHub fetch of {} refused a redirect to another origin: {}", uri, target);
                return Future.failedFuture(
                    new FetcherException("GitHub answered with a redirect to another origin, which is not followed", null)
                );
            }
            checkAllowed(target);
        } catch (FetcherException e) {
            return Future.failedFuture(e);
        }
        return Future.succeededFuture(target);
    }

    private InetAddress resolveChecked(URI uri) throws FetcherException {
        String host = uri.getHost();
        String key = host == null ? "" : host.toLowerCase(Locale.ROOT);
        InetAddress cached = resolvedHosts.get(key);
        if (cached != null) {
            refusePrivateUnlessAllowListed(uri, cached);
            return cached;
        }
        final InetAddress address;
        try {
            address = hostResolver.resolve(host);
        } catch (UnknownHostException e) {
            logger.warn("GitHub fetch could not resolve host {}", host);
            throw new FetcherException("Unable to fetch GitHub content", e);
        }
        if (address == null) {
            logger.warn("GitHub fetch could not resolve host {}", host);
            throw new FetcherException("Unable to fetch GitHub content", null);
        }
        refusePrivateUnlessAllowListed(uri, address);
        resolvedHosts.put(key, address);
        return address;
    }

    // A listed destination is fetched even when private addresses are refused, matching the import rules.
    private void refusePrivateUnlessAllowListed(URI uri, InetAddress address) throws FetcherException {
        if (!allowFromPrivate && isPrivate(address) && !isAllowListed(uri)) {
            logger.warn("GitHub fetch refused a private address for host {}", uri.getHost());
            throw new FetcherException("The GitHub URL is not allowed", null);
        }
    }

    private static InetAddress firstResolvedAddress(String host) throws UnknownHostException {
        InetAddress[] addresses = InetAddress.getAllByName(host);
        if (addresses.length == 0) {
            throw new UnknownHostException(host);
        }
        return addresses[0];
    }

    private static boolean isPrivate(InetAddress address) {
        if (
            address.isAnyLocalAddress() ||
            address.isLoopbackAddress() ||
            address.isLinkLocalAddress() ||
            address.isSiteLocalAddress() ||
            address.isMulticastAddress()
        ) {
            return true;
        }
        // Carrier-grade NAT (100.64.0.0/10): some clouds put metadata services in this range.
        if (address instanceof Inet4Address) {
            byte[] bytes = address.getAddress();
            if (bytes.length == 4 && (bytes[0] & 0xFF) == 100 && (bytes[1] & 0xC0) == 64) {
                return true;
            }
        }
        String ip = address.getHostAddress().toLowerCase(Locale.ROOT);
        return ip.startsWith("fc") || ip.startsWith("fd");
    }

    private static Origin origin(URI uri) {
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        int port = uri.getPort() != -1 ? uri.getPort() : (HTTPS_SCHEME.equals(scheme) ? 443 : 80);
        return new Origin(scheme, uri.getHost() == null ? "" : uri.getHost().toLowerCase(Locale.ROOT), port);
    }

    private record Origin(String scheme, String host, int port) {}

    private Future<Buffer> handleResponse(URI uri, HttpClientResponse response) {
        if (response.statusCode() == HttpStatusCode.OK_200) {
            return response.body();
        }
        // The body is not read: reset the request so a slowly streamed error page does not keep the connection,
        // which the shared pool needs back.
        response.request().reset();
        // The status line names the service that answered: it stays in the server log.
        if (logger.isWarnEnabled()) {
            logger.warn("GitHub fetch of {} failed with status {} {}", uri, response.statusCode(), response.statusMessage());
        }
        if (response.statusCode() == HttpStatusCode.NOT_FOUND_404) {
            return Future.failedFuture(new ResourceNotFoundException("Unable to fetch GitHub content", null));
        }
        return Future.failedFuture(new FetcherException("GitHub answered with an unexpected status", null));
    }

    private static HttpClient buildHttpClient(ClientKey key) {
        final HttpClientOptions options = new HttpClientOptions()
            .setSsl(key.ssl())
            .setTrustAll(true)
            .setMaxPoolSize(MAX_CONNECTIONS)
            .setKeepAlive(false)
            .setTcpKeepAlive(false)
            .setConnectTimeout(key.timeout())
            .setIdleTimeout(key.timeout())
            .setIdleTimeoutUnit(TimeUnit.MILLISECONDS);

        if (key.proxy() != null) {
            options.setProxyOptions(
                new ProxyOptions()
                    .setType(ProxyType.valueOf(key.proxy().type()))
                    .setHost(key.proxy().host())
                    .setPort(key.proxy().port())
                    .setUsername(key.proxy().username())
                    .setPassword(key.proxy().password())
            );
        }

        return key.vertx().createHttpClient(options);
    }

    private record Proxy(String type, String host, int port, String username, String password) {
        // Part of the cache key: never print the password.
        @Override
        public String toString() {
            return "Proxy[type=" + type + ", host=" + host + ", port=" + port + ", username=" + username + ", password=***]";
        }
    }

    private record ClientKey(Vertx vertx, boolean ssl, int timeout, Proxy proxy) {}

    @FunctionalInterface
    interface HostResolver {
        InetAddress resolve(String host) throws UnknownHostException;
    }

    public void setVertx(Vertx vertx) {
        this.vertx = vertx;
    }
}
