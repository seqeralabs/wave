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

package io.seqera.wave.service.stream

import spock.lang.Specification

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import io.micronaut.context.annotation.Property
import io.micronaut.test.annotation.MockBean
import io.micronaut.test.extensions.spock.annotation.MicronautTest
import io.seqera.wave.auth.RegistryHostGuard
import io.seqera.wave.auth.RegistryHostGuardTest
import io.seqera.wave.exception.BadRequestException
import io.seqera.wave.tower.PlatformId
import jakarta.inject.Inject

@MicronautTest
@Property(name = 'wave.security.ssrf-protection.enabled', value = 'true')
class StreamServiceSsrfTest extends Specification {

    /** The stub server is reachable as '127.0.0.1' only, 'localhost' goes through the real checks */
    @MockBean(RegistryHostGuard)
    RegistryHostGuard hostGuard() {
        new RegistryHostGuardTest.StubAllowingGuard(['127.0.0.1'])
    }

    @Inject
    StreamServiceImpl streamService

    HttpServer server
    List<String> hits = []

    def setup() {
        server = HttpServer.create(new InetSocketAddress('127.0.0.1', 0), 0)
        server.createContext('/') { HttpExchange exchange ->
            hits << exchange.requestURI.path
            if( exchange.requestURI.path == '/redirect' ) {
                exchange.responseHeaders.add('Location', "http://localhost:${server.address.port}/internal".toString())
                exchange.sendResponseHeaders(302, -1)
            }
            else {
                final body = 'layer content'.bytes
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

    def 'should reject a layer location on an internal host' () {
        when:
        streamService.stream('http://169.254.169.254/latest/meta-data/', PlatformId.NULL)

        then:
        def e = thrown(BadRequestException)
        e.message == 'Invalid registry hostname'
    }

    def 'should not follow a layer location redirect to an internal host' () {
        when:
        streamService.stream("http://127.0.0.1:${server.address.port}/redirect", PlatformId.NULL)

        then:
        thrown(BadRequestException)
        and:
        hits == ['/redirect']
    }

    def 'should stream a layer location on an allowed host' () {
        when:
        def text = streamService.stream("http://127.0.0.1:${server.address.port}/layer", PlatformId.NULL).text

        then:
        text == 'layer content'
    }

    def 'should not check the location of the blob cache' () {
        when:
        def text = streamService.httpStream0("http://localhost:${server.address.port}/blob-cache").text

        then:
        text == 'layer content'
    }
}
