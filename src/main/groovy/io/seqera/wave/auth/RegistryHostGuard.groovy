/*
 *  Wave, containers provisioning service
 *  Copyright (c) 2026, Seqera Labs
 *
 *  This program is free software: you can redistribute it and/or modify
 *  it under the terms of the GNU Affero General Public License as published by
 *  the Free Software Foundation, either version 3 of the License, or
 *  (at your option) any later version.
 *
 *  This program is distributed in the hope that it will be useful,
 *  but WITHOUT ANY WARRANTY; without even the implied warranty of
 *  MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 *  GNU Affero General Public License for more details.
 *
 *  You should have received a copy of the GNU Affero General Public License
 *  along with this program.  If not, see <https://www.gnu.org/licenses/>.
 */

package io.seqera.wave.auth

import java.net.Inet4Address
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse

import groovy.transform.CompileStatic
import groovy.transform.PackageScope
import groovy.util.logging.Slf4j
import io.seqera.util.net.SsrfValidationException
import io.seqera.util.net.SsrfValidator
import io.seqera.wave.configuration.SsrfConfig
import io.seqera.wave.http.HttpClientFactory
import jakarta.inject.Inject
import jakarta.inject.Singleton
/**
 * Stops registry traffic from reaching internal addresses (SSRF, CWE-918).
 *
 * The registry name, the authentication realm and any redirect location come from the caller or from the
 * registry itself, so each host is validated before Wave connects to it: loopback, private, link-local and
 * cloud metadata addresses, and Kubernetes cluster names, are rejected.
 *
 * The guard is the {@link ProxySelector} of the registry client it provides. It is used as a host check, not to pick
 * a proxy: the JDK HTTP client calls {@link #select} for each request passed to {@code send}, and a
 * {@link SecurityException} thrown there fails the request without connecting. The proxy itself is chosen by the
 * egress proxy selector.
 *
 * The JDK client does not call the selector for the redirects it follows itself: the redirect request reuses the
 * proxy of the original one (JDK 25 {@code HttpRequestImpl}). So the guarded client never follows redirects, and
 * each redirect is sent as a new request: by {@link #send} here, and by {@code ProxyClient} for the registry API.
 * {@code RegistryHostGuardTest} pins this JDK behaviour.
 *
 * All checks are no-ops unless {@code wave.security.ssrf-protection.enabled} is {@code true}, and the plain
 * {@link HttpClientFactory} clients are used instead.
 *
 * Known limitation: the host is resolved to check it, and the JDK HTTP client resolves it again to connect, so a
 * DNS rebinding attack can still win the race. The JVM caches positive lookups for 30 seconds, keyed by the host
 * exactly as spelled, and ignores the DNS TTL. The check resolves the same spelling the client connects to, so the
 * connection normally reuses the checked addresses: the window is limited to a cache entry expiring between the
 * check and the connection.
 */
@Slf4j
@Singleton
@CompileStatic
class RegistryHostGuard extends ProxySelector {

    static final String INVALID_HOST_MESSAGE = 'Invalid registry hostname'

    /** Same limit as the default {@code jdk.httpclient.redirects.retrylimit} of the JDK HTTP client */
    static private final int MAX_REDIRECTS = 5

    static private final List<Integer> REDIRECT_CODES = [301, 302, 303, 307, 308]

    static private final List<String> CLUSTER_DOMAIN_SUFFIXES = ['.svc', '.cluster.local']

    static private final Map<String,Integer> DEFAULT_PORTS = [http: 80, https: 443]

    private final SsrfConfig config

    @Lazy
    private volatile ProxySelector egressProxy = HttpClientFactory.egressProxySelector()

    @Lazy
    private volatile HttpClient guardedNeverRedirectsClient = HttpClientFactory.newNeverRedirectsHttpClient(this)

    @Inject
    RegistryHostGuard(SsrfConfig config) {
        this.config = config
    }

    /**
     * @return A client for requests to a registry that never follows redirects, checking the host of each request
     */
    HttpClient neverRedirectsClient() {
        return config.ssrfProtectionEnabled ? guardedNeverRedirectsClient : HttpClientFactory.neverRedirectsHttpClient()
    }

    /**
     * Send a request to a URI supplied by a caller or by a registry, following redirects.
     *
     * With SSRF protection enabled each redirect is sent as a new request on the guarded client, so its host is
     * checked. Otherwise the redirects are followed by the JDK HTTP client, as before.
     *
     * @param request The request to send
     * @return The response of the last request sent
     * @throws SecurityException when SSRF protection is enabled and a host is not allowed
     */
    HttpResponse<String> send(HttpRequest request) {
        if( !config.ssrfProtectionEnabled )
            return HttpClientFactory.followRedirectsHttpClient().send(request, HttpResponse.BodyHandlers.ofString())
        return sendWithCheckedRedirects(request)
    }

    private HttpResponse<String> sendWithCheckedRedirects(HttpRequest origin) {
        HttpRequest request = origin
        int redirects = 0
        while( true ) {
            final response = guardedNeverRedirectsClient.send(request, HttpResponse.BodyHandlers.ofString())
            final location = response.headers().firstValue('Location').orElse(null)
            if( response.statusCode() !in REDIRECT_CODES || !location || redirects == MAX_REDIRECTS )
                return response
            final target = request.uri().resolve(location)
            // like the JDK client 'NORMAL' policy, never downgrade from https to http
            if( request.uri().scheme == 'https' && target.scheme != 'https' )
                return response
            request = redirectRequest(request, target)
            redirects++
        }
    }

    /**
     * Credentials are only sent again to the origin they were meant for: same scheme, host and port.
     */
    static private HttpRequest redirectRequest(HttpRequest request, URI target) {
        final sameOrigin = isSameOrigin(request.uri(), target)
        return HttpRequest
                .newBuilder(request, (name, value) -> sameOrigin || !name.equalsIgnoreCase('Authorization'))
                .uri(target)
                .GET()
                .build()
    }

    @PackageScope
    static boolean isSameOrigin(URI source, URI target) {
        return source.scheme?.toLowerCase() == target.scheme?.toLowerCase()
                && source.host?.toLowerCase() == target.host?.toLowerCase()
                && effectivePort(source) == effectivePort(target)
    }

    static private int effectivePort(URI uri) {
        if( uri.port != -1 )
            return uri.port
        return DEFAULT_PORTS.getOrDefault(uri.scheme?.toLowerCase(), -1)
    }

    /**
     * Reject a URI whose host is, or resolves to, an internal address.
     *
     * @param uri The URI Wave is about to connect to
     * @throws SecurityException when SSRF protection is enabled and the host is not allowed
     * @throws UnknownHostException when SSRF protection is enabled and the host doesn't resolve. It is an
     *      {@link IOException}, so callers retry it like a connection failure: the DNS failure can be transient
     */
    void checkUri(URI uri) throws UnknownHostException {
        if( !config.ssrfProtectionEnabled )
            return
        checkHost(uri.host)
    }

    @Override
    List<Proxy> select(URI uri) {
        checkUri(uri)
        final egress = egressProxy
        return egress ? egress.select(uri) : List.of(Proxy.NO_PROXY)
    }

    @Override
    void connectFailed(URI uri, SocketAddress address, IOException e) {
        egressProxy?.connectFailed(uri, address, e)
    }

    protected void checkHost(String host) throws UnknownHostException {
        if( !host ) {
            log.warn "SSRF protection rejected a registry URI with no host"
            throw new SecurityException(INVALID_HOST_MESSAGE)
        }
        final normalizedName = host.toLowerCase().replaceAll(/\.$/, '')
        if( CLUSTER_DOMAIN_SUFFIXES.any { String suffix -> normalizedName.endsWith(suffix) } ) {
            log.warn "SSRF protection rejected cluster-internal registry host '${host}'"
            throw new SecurityException(INVALID_HOST_MESSAGE)
        }
        // resolve the host exactly as the URI spells it, like the JDK HTTP client does: the JVM DNS cache is keyed
        // by that spelling, so the connection reuses these addresses instead of making a fresh lookup.
        // SsrfValidator.validateHost(host) would lowercase the name first, and so resolve another cache entry
        for( InetAddress address : resolve(host) )
            checkAddress(host, address)
    }

    /**
     * A host that doesn't resolve stays an UnknownHostException, an IOException that callers retry: the failure
     * can be transient
     */
    protected InetAddress[] resolve(String host) throws UnknownHostException {
        return InetAddress.getAllByName(host)
    }

    static private void checkAddress(String host, InetAddress address) {
        try {
            // an IP literal, so SsrfValidator checks this address and doesn't resolve the name again
            SsrfValidator.validateHost(address.hostAddress)
        }
        catch( SsrfValidationException e ) {
            log.warn "SSRF protection rejected registry host '${host}' - address: ${address.hostAddress}; reason: ${e.message}"
            throw new SecurityException(INVALID_HOST_MESSAGE)
        }
        // the ranges SsrfValidator (lib-util-net 0.2.0) misses
        if( isUnlistedInternalAddress(address) ) {
            log.warn "SSRF protection rejected registry host '${host}' - address: ${address.hostAddress}"
            throw new SecurityException(INVALID_HOST_MESSAGE)
        }
    }

    /**
     * The wildcard address ({@code 0}, {@code 0.0.0.0}, {@code ::}) connects to the local host, and the shared
     * address space {@code 100.64.0.0/10} (RFC 6598) is used for pod networks and some cloud metadata services
     */
    static private boolean isUnlistedInternalAddress(InetAddress address) {
        if( address.isAnyLocalAddress() )
            return true
        final bytes = address.address
        return address instanceof Inet4Address && (bytes[0] & 0xff) == 100 && (bytes[1] & 0xc0) == 64
    }
}
