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
import java.net.http.HttpHeaders
import java.net.http.HttpRequest
import java.net.http.HttpResponse

import groovy.transform.CompileStatic
import groovy.transform.PackageScope
import groovy.util.logging.Slf4j
import io.seqera.util.net.SsrfValidationException
import io.seqera.util.net.SsrfValidator
import io.seqera.wave.configuration.SsrfConfig
import io.seqera.wave.exception.BadRequestException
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
 * All checks are no-ops unless {@code wave.security.ssrf-protection.enabled} is {@code true}.
 *
 * Known limitation: the host is resolved to check it, and the JDK HTTP client resolves it again to connect, so a
 * DNS rebinding attack can still win the race. The JVM caches positive lookups for 30 seconds and ignores the DNS
 * TTL, so the connection normally reuses the checked addresses: the window is limited to a cache entry expiring
 * between the check and the connection.
 */
@Slf4j
@Singleton
@CompileStatic
class RegistryHostGuard {

    static final String INVALID_HOST_MESSAGE = 'Invalid registry hostname'

    /** Same limit as the default {@code jdk.httpclient.redirects.retrylimit} of the JDK HTTP client */
    static private final int MAX_REDIRECTS = 5

    static private final List<Integer> REDIRECT_CODES = [301, 302, 303, 307, 308]

    static private final List<String> CLUSTER_DOMAIN_SUFFIXES = ['.svc', '.cluster.local']

    static private final Map<String,Integer> DEFAULT_PORTS = [http: 80, https: 443]

    private final SsrfConfig config

    @Inject
    RegistryHostGuard(SsrfConfig config) {
        this.config = config
    }

    /**
     * Reject a URI whose host is, or resolves to, an internal address.
     *
     * @param uri The URI Wave is about to connect to
     * @throws BadRequestException when SSRF protection is enabled and the host is not allowed
     * @throws UnknownHostException when SSRF protection is enabled and the host doesn't resolve. It is an
     *      {@link IOException}, so callers retry it like a connection failure: the DNS failure can be transient
     */
    void checkUri(URI uri) throws UnknownHostException {
        if( !config.ssrfProtectionEnabled )
            return
        checkHost(uri.host)
    }

    /**
     * Send a request to a URI supplied by a caller or by a registry, following redirects.
     *
     * @see #send(HttpRequest, HttpResponse.BodyHandler)
     */
    HttpResponse<String> send(HttpRequest request) {
        return send(request, HttpResponse.BodyHandlers.ofString())
    }

    /**
     * Send a request to a URI supplied by a caller or by a registry, following redirects.
     *
     * With SSRF protection enabled the request target and every redirect location are validated before
     * connecting to them. Otherwise the redirects are followed by the JDK HTTP client, as before.
     *
     * @param request The request to send
     * @param handler The handler of the body of the last response
     * @return The response of the last request sent
     * @throws BadRequestException when SSRF protection is enabled and a host is not allowed
     * @throws UnknownHostException when SSRF protection is enabled and a host doesn't resolve
     */
    def <T> HttpResponse<T> send(HttpRequest request, HttpResponse.BodyHandler<T> handler) {
        if( !config.ssrfProtectionEnabled )
            return HttpClientFactory.followRedirectsHttpClient().send(request, handler)
        return sendWithCheckedRedirects(request, handler)
    }

    private <T> HttpResponse<T> sendWithCheckedRedirects(HttpRequest origin, HttpResponse.BodyHandler<T> handler) {
        final HttpClient client = HttpClientFactory.neverRedirectsHttpClient()
        HttpRequest request = origin
        for( int redirects = 0; ; redirects++ ) {
            checkHost(request.uri().host)
            final URI current = request.uri()
            final boolean canFollow = redirects < MAX_REDIRECTS
            // the body of a redirect that is followed is discarded, so that e.g. no stream is left open
            final HttpResponse.BodyHandler<T> discardFollowed = (HttpResponse.ResponseInfo info) ->
                    canFollow && redirectTarget(current, info.statusCode(), info.headers()) != null
                            ? HttpResponse.BodySubscribers.<T>replacing(null)
                            : handler.apply(info)
            final response = client.send(request, discardFollowed)
            final target = canFollow ? redirectTarget(current, response.statusCode(), response.headers()) : null
            if( target == null )
                return response
            request = redirectRequest(request, target)
        }
    }

    /**
     * @return The URI the response redirects to, or {@code null} when it must not be followed. Like the JDK client
     *      'NORMAL' policy, a redirect from https to http is not followed.
     */
    static private URI redirectTarget(URI from, int status, HttpHeaders headers) {
        final location = headers.firstValue('Location').orElse(null)
        if( status !in REDIRECT_CODES || !location )
            return null
        final URI target
        try {
            target = from.resolve(location)
        }
        catch( IllegalArgumentException e ) {
            log.debug "Ignoring invalid redirect location '${location}' from '${from}' - cause: ${e.message}"
            return null
        }
        if( from.scheme == 'https' && target.scheme != 'https' )
            return null
        return target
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

    protected void checkHost(String host) throws UnknownHostException {
        final name = host?.toLowerCase()?.replaceAll(/\.$/, '')
        if( !name ) {
            log.warn "SSRF protection rejected a registry URI with no host"
            throw new BadRequestException(INVALID_HOST_MESSAGE)
        }
        if( CLUSTER_DOMAIN_SUFFIXES.any { String suffix -> name.endsWith(suffix) } ) {
            log.warn "SSRF protection rejected cluster-internal registry host '${host}'"
            throw new BadRequestException(INVALID_HOST_MESSAGE)
        }
        // resolve before SsrfValidator, which reports a host that doesn't resolve as blocked, so that a transient
        // DNS failure stays an IOException that callers retry; SsrfValidator then hits the JVM DNS cache
        final addresses = InetAddress.getAllByName(name)
        try {
            SsrfValidator.validateHost(name)
        }
        catch( SsrfValidationException e ) {
            log.warn "SSRF protection rejected registry host '${host}' - reason: ${e.message}"
            throw new BadRequestException(INVALID_HOST_MESSAGE)
        }
        // the ranges SsrfValidator (lib-util-net 0.2.0) misses
        final blocked = addresses.find { InetAddress address -> isUnlistedInternalAddress(address) }
        if( blocked ) {
            log.warn "SSRF protection rejected registry host '${host}' - address: ${blocked.hostAddress}"
            throw new BadRequestException(INVALID_HOST_MESSAGE)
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
