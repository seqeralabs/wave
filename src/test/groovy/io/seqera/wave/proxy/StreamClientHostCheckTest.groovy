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

package io.seqera.wave.proxy

import spock.lang.Specification

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import io.micronaut.context.annotation.Property
import io.micronaut.http.HttpMethod
import io.micronaut.http.HttpRequest
import io.micronaut.http.client.annotation.Client
import io.micronaut.reactor.http.client.ReactorStreamingHttpClient
import io.micronaut.test.annotation.MockBean
import io.micronaut.test.extensions.spock.annotation.MicronautTest
import io.seqera.wave.auth.RegistryHostGuard
import io.seqera.wave.auth.RegistryHostGuardTest
import io.seqera.wave.core.RegistryProxyService
import io.seqera.wave.exception.BadRequestException
import jakarta.inject.Inject

@MicronautTest
@Property(name = 'wave.security.ssrf-protection.enabled', value = 'true')
class StreamClientHostCheckTest extends Specification {

    /** The stub server is reachable as '127.0.0.1' only, 'localhost' goes through the real checks */
    @MockBean(RegistryHostGuard)
    RegistryHostGuard hostGuard() {
        new RegistryHostGuardTest.StubAllowingGuard(['127.0.0.1'])
    }

    @Inject
    @Client(RegistryProxyService.STREAM_CLIENT_ID)
    ReactorStreamingHttpClient streamClient

    HttpServer server
    List<String> hits = []

    def setup() {
        server = HttpServer.create(new InetSocketAddress('127.0.0.1', 0), 0)
        server.createContext('/') { HttpExchange exchange ->
            hits << exchange.requestURI.path
            if( exchange.requestURI.path == '/v2/foo/blobs/sha256:0000' ) {
                exchange.responseHeaders.add('Location', "http://localhost:${server.address.port}/internal".toString())
                exchange.sendResponseHeaders(302, -1)
            }
            else {
                final body = 'blob content'.bytes
                exchange.sendResponseHeaders(200, body.length)
                exchange.responseBody.write(body)
            }
            exchange.close()
        }
        server.start()
    }

    def cleanup() {
        server?.stop(0)
    }

    private String stream(String path) {
        final request = HttpRequest.create(HttpMethod.GET, "http://127.0.0.1:${server.address.port}${path}".toString())
        return streamClient.dataStream(request).map { new String(it.toByteArray()) }.collectList().block().join()
    }

    def 'should not follow a blob redirect to an internal host' () {
        when:
        stream('/v2/foo/blobs/sha256:0000')

        then:
        def e = thrown(BadRequestException)
        e.message == 'Invalid registry hostname'
        and:
        hits == ['/v2/foo/blobs/sha256:0000']
    }

    def 'should stream a blob from an allowed host' () {
        expect:
        stream('/v2/foo/blobs/sha256:1111') == 'blob content'
    }
}
