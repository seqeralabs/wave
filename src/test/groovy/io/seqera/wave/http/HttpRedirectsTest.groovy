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

import spock.lang.Specification
import spock.lang.Unroll

import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.util.function.Consumer

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import io.seqera.wave.auth.RegistryHostGuardTest

class HttpRedirectsTest extends Specification {

    static private HttpRequest get(String uri) {
        HttpRequest.newBuilder(new URI(uri)).GET().build()
    }

    static private void reply(HttpExchange exchange, int status, Map<String,String> headers=[:], String body=null) {
        headers.each { k, v -> exchange.responseHeaders.add(k, v) }
        final bytes = body?.bytes
        exchange.sendResponseHeaders(status, bytes ? bytes.length : -1)
        if( bytes )
            exchange.responseBody.write(bytes)
        exchange.close()
    }

    HttpServer server
    List<String> hits = []
    List<String> authorizations = []
    List<String> checked = []

    /** Records each URI it is asked to check, and rejects internal hosts other than the local stub server */
    private Consumer<URI> check(List<String> allowed=['127.0.0.1']) {
        final guard = new RegistryHostGuardTest.StubAllowingGuard(allowed)
        return { URI uri -> checked << uri.toString(); guard.checkUri(uri) } as Consumer<URI>
    }

    private int startServer(Closure<Void> handler) {
        server = HttpServer.create(new InetSocketAddress('127.0.0.1', 0), 0)
        server.createContext('/') { HttpExchange exchange ->
            hits << exchange.requestURI.toString()
            authorizations << exchange.requestHeaders.getFirst('Authorization')
            handler.call(exchange)
        }
        server.start()
        return server.address.port
    }

    def cleanup() {
        server?.stop(0)
    }

    def 'should check the request target before connecting' () {
        when:
        HttpRedirects.send(get('http://169.254.169.254/latest/meta-data/'), HttpResponse.BodyHandlers.ofString(), check())

        then:
        def e = thrown(SecurityException)
        e.message == 'Invalid registry hostname'
    }

    def 'should reject a redirect to an internal host without following it' () {
        given:
        def port = startServer { reply(it, 302, [Location: "http://localhost:${server.address.port}/blocked".toString()]) }

        when:
        HttpRedirects.send(get("http://127.0.0.1:$port/v2/"), HttpResponse.BodyHandlers.ofString(), check())

        then:
        def e = thrown(SecurityException)
        e.message == 'Invalid registry hostname'
        and:
        hits == ['/v2/']
        checked == ["http://127.0.0.1:$port/v2/".toString(), "http://localhost:$port/blocked".toString()]
    }

    def 'should follow a redirect to an allowed host' () {
        given:
        def port = startServer { HttpExchange exchange ->
            if( exchange.requestURI.path == '/v2/' )
                reply(exchange, 307, [Location: '/token'])
            else
                reply(exchange, 200, [:], '{"token":"abc"}')
        }

        when:
        def response = HttpRedirects.send(get("http://127.0.0.1:$port/v2/"), HttpResponse.BodyHandlers.ofString(), check())

        then:
        response.statusCode() == 200
        response.body() == '{"token":"abc"}'
        hits == ['/v2/', '/token']
        checked == ["http://127.0.0.1:$port/v2/".toString(), "http://127.0.0.1:$port/token".toString()]
    }

    def 'should close the body of a followed redirect' () {
        given:
        def port = startServer { HttpExchange exchange ->
            if( exchange.requestURI.path == '/layer' )
                reply(exchange, 302, [Location: '/storage'], 'redirect body')
            else
                reply(exchange, 200, [:], 'layer content')
        }
        and:
        def closed = []
        HttpResponse.BodyHandler<InputStream> handler = { HttpResponse.ResponseInfo info ->
            HttpResponse.BodySubscribers.mapping(HttpResponse.BodySubscribers.ofInputStream(), { InputStream stream ->
                new FilterInputStream(stream) {
                    @Override
                    void close() throws IOException { closed << info.statusCode(); super.close() }
                }
            })
        } as HttpResponse.BodyHandler<InputStream>

        when:
        def response = HttpRedirects.send(get("http://127.0.0.1:$port/layer"), handler, check())

        then:
        response.body().text == 'layer content'
        closed.first() == 302
        hits == ['/layer', '/storage']
    }

    def 'should send the credentials only to the same origin' () {
        given:
        def port = startServer { HttpExchange exchange ->
            final path = exchange.requestURI.path
            if( path == '/v2/' )
                reply(exchange, 302, [Location: '/same-origin'])
            else if( path == '/same-origin' )
                reply(exchange, 302, [Location: "http://localhost:${server.address.port}/other-origin".toString()])
            else
                reply(exchange, 200, [:], 'ok')
        }
        def request = HttpRequest.newBuilder(new URI("http://127.0.0.1:$port/v2/"))
                .GET()
                .header('Authorization', 'Basic c2VjcmV0')
                .build()

        when:
        def response = HttpRedirects.send(request, HttpResponse.BodyHandlers.ofString(), check(['127.0.0.1', 'localhost']))

        then:
        response.statusCode() == 200
        hits == ['/v2/', '/same-origin', '/other-origin']
        authorizations == ['Basic c2VjcmV0', 'Basic c2VjcmV0', null]
    }

    @Unroll
    def 'should check whether #source and #target have the same origin' () {
        expect:
        HttpRedirects.isSameOrigin(new URI(source), new URI(target)) == expected

        where:
        source                          | target                            | expected
        'https://quay.io/v2/'           | 'https://quay.io/token'           | true
        'https://quay.io/v2/'           | 'https://QUAY.IO/token'           | true
        'https://quay.io/v2/'           | 'https://quay.io:443/token'       | true
        'http://quay.io/v2/'            | 'http://quay.io:80/token'         | true
        'https://quay.io:5000/v2/'      | 'https://quay.io:5000/token'      | true
        'https://quay.io/v2/'           | 'https://quay.io:8443/token'      | false
        'https://quay.io:5000/v2/'      | 'https://quay.io/token'           | false
        'http://quay.io/v2/'            | 'https://quay.io/token'           | false
        'https://quay.io/v2/'           | 'https://cdn.quay.io/token'       | false
    }

    def 'should stop following redirects after the limit' () {
        given:
        def port = startServer { HttpExchange exchange ->
            final n = exchange.requestURI.path.substring(1) as int
            reply(exchange, 302, [Location: "/${n + 1}".toString()])
        }

        when:
        def response = HttpRedirects.send(get("http://127.0.0.1:$port/0"), HttpResponse.BodyHandlers.ofString(), check())

        then:
        response.statusCode() == 302
        hits == ['/0', '/1', '/2', '/3', '/4', '/5']
    }

    def 'should follow redirects with the JDK client when there is no check' () {
        given:
        def port = startServer { HttpExchange exchange ->
            if( exchange.requestURI.path == '/v2/' )
                reply(exchange, 302, [Location: '/internal'])
            else
                reply(exchange, 200, [:], 'internal')
        }

        when:
        def response = HttpRedirects.send(get("http://127.0.0.1:$port/v2/"), HttpResponse.BodyHandlers.ofString(), null)

        then:
        response.statusCode() == 200
        response.body() == 'internal'
    }
}
