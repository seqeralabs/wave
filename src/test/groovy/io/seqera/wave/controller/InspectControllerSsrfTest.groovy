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

package io.seqera.wave.controller

import spock.lang.Specification
import spock.lang.Unroll

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import io.micronaut.context.annotation.Property
import io.micronaut.http.HttpRequest
import io.micronaut.http.HttpStatus
import io.micronaut.http.client.HttpClient
import io.micronaut.http.client.annotation.Client
import io.micronaut.http.client.exceptions.HttpClientResponseException
import io.micronaut.test.annotation.MockBean
import io.micronaut.test.extensions.spock.annotation.MicronautTest
import io.seqera.wave.api.ContainerInspectRequest
import io.seqera.wave.auth.RegistryHostGuard
import io.seqera.wave.auth.RegistryHostGuardTest
import jakarta.inject.Inject

/**
 * Reproduces the SSRF reported in COMP-3220 against {@code POST /v1alpha1/inspect}
 */
@MicronautTest
@Property(name = 'wave.security.ssrf-protection.enabled', value = 'true')
class InspectControllerSsrfTest extends Specification {

    /** The stub registry is reachable as 'localhost', every other host goes through the real checks */
    @MockBean(RegistryHostGuard)
    RegistryHostGuard hostGuard() {
        new RegistryHostGuardTest.StubAllowingGuard(['localhost'])
    }

    @Inject
    @Client('/')
    HttpClient client

    HttpServer registry

    def cleanup() {
        registry?.stop(0)
    }

    private void inspect(String image) {
        client.toBlocking().exchange(HttpRequest.POST('/v1alpha1/inspect', new ContainerInspectRequest(containerImage: image)), String)
    }

    @Unroll
    def 'should reject the internal registry #image' () {
        when:
        inspect(image)

        then:
        def e = thrown(HttpClientResponseException)
        e.status == HttpStatus.BAD_REQUEST
        e.response.getBody(String).get().contains(error)

        where:
        // a host of 'wave.proxy.deny-registries' is refused by name, before any connection
        image                               | error
        'kubernetes.default.svc/probe:1'    | 'Container image not allowed'
        '127.0.0.1:8080/probe:1'            | 'Container image not allowed'
        '169.254.169.254/probe:1'           | 'Container image not allowed'
        '10.0.0.1:8080/probe:1'             | 'Invalid registry hostname'
        '169.254.169.254.nip.io/probe:1'    | 'Invalid registry hostname'
    }

    /** Refused as an invalid image name; like any invalid image name, inspect answers it with a 500 */
    @Unroll
    def 'should reject the encoded registry name #image' () {
        when:
        inspect(image)

        then:
        def e = thrown(HttpClientResponseException)
        e.response.getBody(String).get().contains('Invalid container image name')

        where:
        image << [
                '10.0.0.1%3A8080%2F@quay.io/probe:1',
                '169.254.169.254%2Flatest%2Fmeta-data%2F%3F@quay.io/probe:1',
        ]
    }

    def 'should not fetch an internal authentication realm' () {
        given:
        def hits = []
        registry = HttpServer.create(new InetSocketAddress('127.0.0.1', 0), 0)
        def port = registry.address.port
        registry.createContext('/') { HttpExchange exchange ->
            hits << exchange.requestURI.path
            if( exchange.requestURI.path == '/internal-secret' ) {
                final body = '{"AccessKeyId":"INTERNAL-ONLY-SECRET"}'.bytes
                exchange.sendResponseHeaders(200, body.length)
                exchange.responseBody.write(body)
            }
            else {
                exchange.responseHeaders.add('WWW-Authenticate', "Bearer realm=\"http://127.0.0.1:${port}/internal-secret\",service=\"x\"")
                exchange.sendResponseHeaders(401, -1)
            }
            exchange.close()
        }
        registry.start()

        when:
        inspect("localhost:${port}/foo/bar:1")

        then:
        def e = thrown(HttpClientResponseException)
        e.status == HttpStatus.BAD_REQUEST
        !e.response.getBody(String).get().contains('INTERNAL-ONLY-SECRET')
        and:
        hits == ['/v2/']
    }
}
