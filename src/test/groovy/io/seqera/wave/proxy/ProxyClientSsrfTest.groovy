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
import spock.lang.Unroll

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import io.micronaut.test.extensions.spock.annotation.MicronautTest
import io.seqera.wave.auth.RegistryAuth
import io.seqera.wave.auth.RegistryAuthService
import io.seqera.wave.auth.RegistryHostGuardTest
import io.seqera.wave.auth.RegistryInfo
import io.seqera.wave.configuration.HttpClientConfig
import io.seqera.wave.http.HttpClientFactory
import jakarta.inject.Inject

@MicronautTest
class ProxyClientSsrfTest extends Specification {

    @Inject
    HttpClientConfig httpConfig

    HttpServer server
    List<String> hits = []

    def setup() {
        server = HttpServer.create(new InetSocketAddress('127.0.0.1', 0), 0)
        server.createContext('/') { HttpExchange exchange ->
            hits << exchange.requestURI.path
            exchange.responseHeaders.add('Location', 'https://169.254.169.254/latest/meta-data/')
            exchange.sendResponseHeaders(307, -1)
            exchange.close()
        }
        server.start()
    }

    def cleanup() {
        server?.stop(0)
    }

    private ProxyClient proxyClient() {
        final endpoint = new URI("http://127.0.0.1:${server.address.port}/v2/")
        final guard = new RegistryHostGuardTest.StubAllowingGuard(['127.0.0.1'])
        new ProxyClient(HttpClientFactory.neverRedirectsHttpClient(), httpConfig, guard)
                .withImage('library/hello')
                .withRegistry(new RegistryInfo('127.0.0.1', endpoint, new RegistryAuth(endpoint)))
                .withLoginService(Mock(RegistryAuthService))
    }

    def 'should not follow a blob redirect to an internal host' () {
        given:
        def client = proxyClient()

        when:
        client.getString('/v2/library/hello/blobs/sha256:0000')

        then:
        def e = thrown(SecurityException)
        e.message == 'Invalid registry hostname'
        and:
        hits == ['/v2/library/hello/blobs/sha256:0000']
    }

    def 'should reject the registry host itself' () {
        given:
        def endpoint = new URI('http://169.254.169.254/v2/')
        def client = proxyClient().withRegistry(new RegistryInfo('169.254.169.254', endpoint, new RegistryAuth(endpoint)))

        when:
        client.head('/v2/library/hello/manifests/latest')

        then:
        def e = thrown(SecurityException)
        e.message == 'Invalid registry hostname'
    }

    def 'should send the first request to the host the guard checked' () {
        given:
        def endpoint = new URI('https://10.0.0.1%3A8080%2F@registry.example/v2/')
        def client = new ProxyClient(HttpClientFactory.neverRedirectsHttpClient(), httpConfig, new RegistryHostGuardTest.StubAllowingGuard([]))
                .withRegistry(new RegistryInfo('registry.example', endpoint, new RegistryAuth(endpoint)))

        when:
        def target = client.makeUri('/v2/library/hello/manifests/latest')

        then:
        target.host == endpoint.host
        target.port == -1
        target.path == '/v2/library/hello/manifests/latest'
    }

    @Unroll
    def 'should report a blocked authentication realm as a bad request on #method' () {
        given:
        def loginService = Mock(RegistryAuthService) {
            getAuthorization(_, _, _) >> { throw new SecurityException('Invalid registry hostname') }
        }
        def client = proxyClient().withLoginService(loginService)

        when:
        request.call(client)

        then:
        def e = thrown(SecurityException)
        e.message == 'Invalid registry hostname'
        hits == []

        where:
        method  | request
        'GET'   | { ProxyClient c -> c.getString('/v2/library/hello/manifests/latest') }
        'PUT'   | { ProxyClient c -> c.put('/v2/library/hello/manifests/latest', 'x'.bytes, 'application/json') }
    }
}
