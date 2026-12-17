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

import java.util.function.Consumer

import groovy.transform.CompileStatic
import groovy.util.logging.Slf4j
import io.seqera.util.net.SsrfValidationException
import io.seqera.util.net.SsrfValidator
import io.seqera.wave.configuration.SsrfConfig
import jakarta.inject.Inject
import jakarta.inject.Singleton
/**
 * Stops registry traffic from reaching internal addresses (SSRF, CWE-918).
 *
 * The registry name, the authentication realm and any redirect location come from the caller or from the
 * registry itself, so each host is validated before Wave connects to it: loopback, private, link-local and
 * cloud metadata addresses are rejected, and so is a host that doesn't resolve.
 *
 * The guard only checks URIs, it doesn't send requests. Each request to such a URI is checked by its sender:
 * {@code ProxyClient} for the registry API, including each redirect it follows, and
 * {@link io.seqera.wave.http.HttpRedirects} for the registry lookup, login and token requests, and for the
 * stream locations.
 *
 * All checks are no-ops unless {@code wave.security.ssrf-protection.enabled} is {@code true}.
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
class RegistryHostGuard {

    static final String INVALID_HOST_MESSAGE = 'Invalid registry hostname'

    private final SsrfConfig config

    @Inject
    RegistryHostGuard(SsrfConfig config) {
        this.config = config
    }

    /**
     * @return The check of the URIs to connect to, for {@link io.seqera.wave.http.HttpRedirects}, or {@code null}
     *      when SSRF protection is disabled, so that the redirects are followed by the JDK client as before
     */
    Consumer<URI> uriCheck() {
        return config.ssrfProtectionEnabled ? this::checkUri : null
    }

    /**
     * Reject a URI whose host is, or resolves to, an internal address.
     *
     * @param uri The URI Wave is about to connect to
     * @throws SecurityException when SSRF protection is enabled and the host is not allowed
     */
    void checkUri(URI uri) {
        if( !config.ssrfProtectionEnabled )
            return
        checkHost(uri.host)
    }

    protected void checkHost(String host) {
        if( !host ) {
            log.warn "SSRF protection rejected a registry URI with no host"
            throw new SecurityException(INVALID_HOST_MESSAGE)
        }
        // resolve the host exactly as the URI spells it, like the JDK HTTP client does: the JVM DNS cache is keyed
        // by that spelling, so the connection reuses these addresses instead of making a fresh lookup.
        // SsrfValidator.validateHost(host) would lowercase the name first, and so resolve another cache entry
        for( InetAddress address : resolve(host) )
            checkAddress(host, address)
    }

    protected InetAddress[] resolve(String host) {
        try {
            return InetAddress.getAllByName(host)
        }
        catch( UnknownHostException e ) {
            log.warn "SSRF protection rejected registry host '${host}' - reason: it does not resolve"
            throw new SecurityException(INVALID_HOST_MESSAGE)
        }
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
    }
}
