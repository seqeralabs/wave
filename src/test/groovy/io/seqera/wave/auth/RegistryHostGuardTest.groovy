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

import spock.lang.Specification
import spock.lang.Unroll

import java.net.http.HttpRequest

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import io.seqera.wave.configuration.SsrfConfig
import io.seqera.wave.exception.BadRequestException

class RegistryHostGuardTest extends Specification {

    /**
     * Lets the local stub server through: it listens on the loopback address, which the guard rejects
     */
    static class StubAllowingGuard extends RegistryHostGuard {
        final List<String> stubHosts

        StubAllowingGuard(List<String> stubHosts) {
            super(new SsrfConfig(ssrfProtectionEnabled: true))
            this.stubHosts = stubHosts
        }

        @Override
        protected void checkHost(String host) {
            if( host in stubHosts )
                return
            super.checkHost(host)
        }
    }

    static private RegistryHostGuard guard(boolean enabled) {
        new RegistryHostGuard(new SsrfConfig(ssrfProtectionEnabled: enabled))
    }

    static private RegistryHostGuard stubAllowingGuard() {
        new StubAllowingGuard(['127.0.0.1', 'localhost'])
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

    @Unroll
    def 'should reject the internal host #uri' () {
        when:
        guard(true).checkUri(new URI(uri))

        then:
        def e = thrown(BadRequestException)
        e.message == 'Invalid registry hostname'

        where:
        uri << [
                'https://127.0.0.1:8080/v2/',
                'http://localhost/v2/',
                'https://10.0.0.1:8080/v2/',
                'https://172.16.0.1/v2/',
                'https://192.168.1.1/v2/',
                'https://169.254.169.254/v2/',
                'https://169.254.170.2/v2/',
                'https://[::1]/v2/',
                'https://[fd00:ec2::254]/v2/',
                'https://kubernetes.default.svc/v2/',
                'https://kubernetes.default.svc./v2/',
                'https://kubernetes.default.svc.cluster.local/v2/',
                'https://registry.KUBE-SYSTEM.SVC:5000/v2/',
                'https://169.254.169.254.nip.io/v2/',
                'https://0:8080/v2/',
                'https://0.0/v2/',
                'https://[::]/v2/',
                'https://100.64.0.1/v2/',
                'https://100.100.100.200/v2/',
                'https://100.127.255.255/v2/',
                'http://169.254.169.254/latest/meta-data/iam/security-credentials/',
        ]
    }

    def 'should report a host that does not resolve as an IO error, not as a blocked host' () {
        when:
        guard(true).checkUri(new URI('https://registry.invalid/v2/'))

        then:
        thrown(UnknownHostException)
    }

    /**
     * Resolves every host to the given address and records the names it was asked to resolve
     */
    static class RecordingGuard extends RegistryHostGuard {
        final List<String> resolved = []
        final byte[] address

        RecordingGuard(List<Integer> address) {
            super(new SsrfConfig(ssrfProtectionEnabled: true))
            this.address = address as byte[]
        }

        @Override
        protected InetAddress[] resolve(String host) throws UnknownHostException {
            resolved << host
            return [InetAddress.getByAddress(host, address)] as InetAddress[]
        }
    }

    def 'should resolve the host as the URI spells it, like the HTTP client' () {
        given:
        def guard = new RecordingGuard([1, 1, 1, 1])

        when:
        guard.checkUri(new URI('http://Rebind.Attacker.Example./x'))

        then:
        guard.resolved == ['Rebind.Attacker.Example.']
    }

    def 'should reject a host whose resolved address is internal' () {
        given:
        def guard = new RecordingGuard([10, 0, 0, 1])

        when:
        guard.checkUri(new URI('http://Rebind.Attacker.Example./x'))

        then:
        def e = thrown(BadRequestException)
        e.message == 'Invalid registry hostname'
        guard.resolved == ['Rebind.Attacker.Example.']
    }

    def 'should reject a URI without host' () {
        when:
        guard(true).checkUri(new URI('https:///v2/'))

        then:
        thrown(BadRequestException)
    }

    @Unroll
    def 'should allow the public host #uri' () {
        when:
        guard(true).checkUri(new URI(uri))

        then:
        noExceptionThrown()

        where:
        uri << [
                'https://quay.io/v2/',
                // next to the shared address space 100.64.0.0/10
                'https://100.63.255.255/v2/',
                'https://100.128.0.1/v2/',
        ]
    }

    def 'should not check hosts when protection is disabled' () {
        when:
        guard(false).checkUri(new URI('https://169.254.169.254/v2/'))

        then:
        noExceptionThrown()
    }

    def 'should reject the request target before connecting' () {
        when:
        guard(true).send(HttpRequest.newBuilder(new URI('http://169.254.169.254/latest/meta-data/')).GET().build())

        then:
        thrown(BadRequestException)
    }

    def 'should reject a redirect to an internal host without following it' () {
        given:
        def port = startServer { reply(it, 302, [Location: 'https://169.254.169.254/latest/meta-data/']) }

        when:
        stubAllowingGuard().send(HttpRequest.newBuilder(new URI("http://127.0.0.1:$port/v2/")).GET().build())

        then:
        def e = thrown(BadRequestException)
        e.message == 'Invalid registry hostname'
        and:
        hits == ['/v2/']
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
        def response = stubAllowingGuard().send(HttpRequest.newBuilder(new URI("http://127.0.0.1:$port/v2/")).GET().build())

        then:
        response.statusCode() == 200
        response.body() == '{"token":"abc"}'
        hits == ['/v2/', '/token']
    }

    def 'should send the credentials only to the original host' () {
        given:
        def port = startServer { HttpExchange exchange ->
            final path = exchange.requestURI.path
            if( path == '/v2/' )
                reply(exchange, 302, [Location: '/same-host'])
            else if( path == '/same-host' )
                reply(exchange, 302, [Location: "http://localhost:${server.address.port}/other-host".toString()])
            else
                reply(exchange, 200, [:], 'ok')
        }
        def request = HttpRequest.newBuilder(new URI("http://127.0.0.1:$port/v2/"))
                .GET()
                .header('Authorization', 'Basic c2VjcmV0')
                .build()

        when:
        def response = stubAllowingGuard().send(request)

        then:
        response.statusCode() == 200
        hits == ['/v2/', '/same-host', '/other-host']
        authorizations == ['Basic c2VjcmV0', 'Basic c2VjcmV0', null]
    }

    def 'should not send the credentials to another port of the same host' () {
        given:
        def other = HttpServer.create(new InetSocketAddress('127.0.0.1', 0), 0)
        def otherAuthorizations = []
        other.createContext('/') { HttpExchange exchange ->
            otherAuthorizations << exchange.requestHeaders.getFirst('Authorization')
            reply(exchange, 200, [:], 'ok')
        }
        other.start()
        and:
        def port = startServer { reply(it, 302, [Location: "http://127.0.0.1:${other.address.port}/other-port".toString()]) }
        def request = HttpRequest.newBuilder(new URI("http://127.0.0.1:$port/v2/"))
                .GET()
                .header('Authorization', 'Basic c2VjcmV0')
                .build()

        when:
        def response = stubAllowingGuard().send(request)

        then:
        response.statusCode() == 200
        authorizations == ['Basic c2VjcmV0']
        otherAuthorizations == [null]

        cleanup:
        other?.stop(0)
    }

    @Unroll
    def 'should check whether #source and #target have the same origin' () {
        expect:
        RegistryHostGuard.isSameOrigin(new URI(source), new URI(target)) == expected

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
        def response = stubAllowingGuard().send(HttpRequest.newBuilder(new URI("http://127.0.0.1:$port/0")).GET().build())

        then:
        response.statusCode() == 302
        hits == ['/0', '/1', '/2', '/3', '/4', '/5']
    }

    def 'should follow redirects without checks when protection is disabled' () {
        given:
        def port = startServer { HttpExchange exchange ->
            if( exchange.requestURI.path == '/v2/' )
                reply(exchange, 302, [Location: '/internal'])
            else
                reply(exchange, 200, [:], 'internal')
        }

        when:
        def response = guard(false).send(HttpRequest.newBuilder(new URI("http://127.0.0.1:$port/v2/")).GET().build())

        then:
        response.statusCode() == 200
        response.body() == 'internal'
    }
}
