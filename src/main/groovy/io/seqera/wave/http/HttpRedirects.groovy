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
package io.seqera.wave.http

import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.util.function.Consumer

import groovy.transform.CompileStatic
import groovy.transform.PackageScope
import io.micronaut.core.annotation.Nullable
import static io.seqera.wave.WaveDefault.HTTP_REDIRECT_CODES
/**
 * Send a request following its redirects one at a time, so that each location can be checked before connecting to it.
 *
 * The JDK HTTP client can follow redirects by itself, but it offers no hook to check the location of a redirect
 * before sending the request. The redirects are followed with the same policy as its {@code Redirect.NORMAL}: at
 * most 5 redirects, never from https to http, and the {@code Authorization} header is sent again only to the same
 * origin.
 *
 * Without a check, the redirects are followed by the JDK client itself.
 */
@CompileStatic
class HttpRedirects {

    /** Same limit as the default {@code jdk.httpclient.redirects.retrylimit} of the JDK HTTP client */
    static final int MAX_REDIRECTS = 5

    static private final Map<String,Integer> DEFAULT_PORTS = [http: 80, https: 443]

    /**
     * @param request The request to send
     * @param handler The handler of the response bodies
     * @param check Invoked with the URI of the request and of each redirect, before sending it: throw to stop.
     *      When {@code null} the redirects are followed by the JDK client, {@code Redirect.NORMAL} policy
     * @return The response of the last request sent
     */
    static <T> HttpResponse<T> send(HttpRequest request, HttpResponse.BodyHandler<T> handler, @Nullable Consumer<URI> check) {
        if( check == null )
            return HttpClientFactory.followRedirectsHttpClient().send(request, handler)
        final client = HttpClientFactory.neverRedirectsHttpClient()
        int redirects = 0
        while( true ) {
            check.accept(request.uri())
            final response = client.send(request, handler)
            final location = response.headers().firstValue('Location').orElse(null)
            if( response.statusCode() !in HTTP_REDIRECT_CODES || !location || redirects == MAX_REDIRECTS )
                return response
            final target = request.uri().resolve(location)
            // like the JDK client 'NORMAL' policy, never downgrade from https to http
            if( request.uri().scheme == 'https' && target.scheme != 'https' )
                return response
            // don't leave the body of a followed redirect open, e.g. a stream
            if( response.body() instanceof Closeable )
                (response.body() as Closeable).close()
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
}
