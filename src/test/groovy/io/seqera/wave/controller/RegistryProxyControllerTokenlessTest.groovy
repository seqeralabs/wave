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

import io.micronaut.http.HttpHeaders
import io.micronaut.http.HttpMethod
import io.micronaut.http.HttpRequest
import io.seqera.wave.configuration.BuildConfig
import io.seqera.wave.core.RegistryProxyService
import io.seqera.wave.core.RoutePath
import io.seqera.wave.proxy.DelegateResponse
import io.seqera.wave.storage.DockerDigestStore
import io.seqera.wave.storage.Storage
import io.seqera.wave.storage.ZippedDigestStore
import io.seqera.wave.exception.DockerRegistryException
import io.seqera.wave.service.request.ContainerRequest
import io.seqera.wave.tower.PlatformId

/**
 * Verify requests without a Wave token cannot reach the registries Wave owns
 */
class RegistryProxyControllerTokenlessTest extends Specification {

    def 'should deny a request without wave token to registry #REGISTRY'() {
        given:
        def controller = new RegistryProxyController()
        controller.@buildConfig = new BuildConfig(defaultBuildRepository: 'private.cr.seqera.io/wave/build', defaultCacheRepository: 'cache.seqera.io/wave/cache')
        controller.@denyRegistries = ['169.254.169.254', ' Metadata.Google.Internal ']
        def route = RoutePath.v2tokenlessPath('manifests', REGISTRY, 'some/image', 'latest')

        when:
        controller.checkTokenlessRoute(route)
        then:
        def e = thrown(DockerRegistryException)
        e.statusCode.code == 403
        e.error == 'DENIED'
        e.message == "Access to registry '$REGISTRY' requires a Wave container token"

        where:
        REGISTRY                    | _
        'private.cr.seqera.io'      | _     // build repository
        'cache.seqera.io'           | _     // cache repository
        '169.254.169.254'           | _     // configured
        'metadata.google.internal'  | _     // configured, case and spaces ignored
    }

    def 'should allow request #ROUTE'() {
        given:
        def controller = new RegistryProxyController()
        controller.@buildConfig = new BuildConfig(defaultBuildRepository: 'private.cr.seqera.io/wave/build', defaultCacheRepository: 'private.cr.seqera.io/wave/cache')
        controller.@denyRegistries = ['169.254.169.254']

        when:
        controller.checkTokenlessRoute(ROUTE)
        then:
        noExceptionThrown()

        where:
        ROUTE << [
            // other registries are served without token, but without wave credentials
            RoutePath.v2tokenlessPath('manifests', 'docker.io', 'library/ubuntu', 'latest'),
            RoutePath.v2tokenlessPath('blobs', 'quay.io', 'biocontainers/samtools', 'sha256:abc'),
            // a request with a wave token can reach the build repository
            RoutePath.v2path('manifests', 'private.cr.seqera.io', 'wave/build', 'abc', ContainerRequest.of(PlatformId.NULL), '1234'),
        ]
    }

    def 'should not serve an anonymous manifest from the cache'() {
        given:
        def storage = Mock(Storage)
        def proxyService = Mock(RegistryProxyService)
        def controller = new RegistryProxyController()
        controller.@storage = storage
        controller.@proxyService = proxyService
        and:
        def manifest = ZippedDigestStore.fromUncompressed('{}'.bytes, 'application/vnd.oci.image.manifest.v1+json', 'sha256:abc', 2)
        def route = RoutePath.v2tokenlessPath('manifests', 'docker.io', 'library/ubuntu', REFERENCE)

        when:
        def resp = controller.handleGet0(route, request(METHOD))
        then:
        0 * storage._
        1 * proxyService.handleManifest(route, _) >> manifest
        and:
        resp.status.code == 200
        resp.headers.get('docker-content-digest') == 'sha256:abc'

        where:
        METHOD          | REFERENCE
        HttpMethod.GET  | 'latest'
        HttpMethod.GET  | 'sha256:abc'
        HttpMethod.HEAD | 'latest'
    }

    def 'should not serve an anonymous blob from the cache'() {
        given:
        def storage = Mock(Storage)
        def proxyService = Mock(RegistryProxyService)
        def controller = new RegistryProxyController()
        controller.@storage = storage
        controller.@proxyService = proxyService
        and:
        def route = RoutePath.v2tokenlessPath('blobs', 'docker.io', 'library/ubuntu', 'sha256:abc')
        def redirect = new DelegateResponse(statusCode: 307, location: 'https://cdn.io/blob', headers: [:])

        when:
        def resp = controller.handleGet0(route, request(HttpMethod.GET))
        then:
        0 * storage._
        1 * proxyService.handleRequest(route, _) >> redirect
        and:
        resp.status.code == 307
        resp.headers.get('Location') == 'https://cdn.io/blob'

        when:
        resp = controller.handleGet0(route, request(HttpMethod.HEAD))
        then:
        0 * storage._
        1 * proxyService.handleHead(route, _) >> new DelegateResponse(statusCode: 200, headers: [:])
        and:
        resp.status.code == 200
    }

    def 'should not follow a cached docker redirect for an anonymous blob'() {
        given:
        def storage = Mock(Storage)
        def proxyService = Mock(RegistryProxyService)
        def controller = new RegistryProxyController()
        controller.@storage = storage
        controller.@proxyService = proxyService
        and:
        def route = RoutePath.v2tokenlessPath('blobs', 'docker.io', 'library/ubuntu', 'sha256:abc')
        // a blob cached by a request with credentials, mapped to a private repository
        storage.getBlob(_) >> Optional.of(new DockerDigestStore('docker://private.io/v2/foo/blobs/sha256:abc', 'application/octet-stream', 'sha256:abc', 10))

        when:
        def resp = controller.handleGet0(route, request(HttpMethod.GET))
        then:
        0 * storage._
        1 * proxyService.handleRequest({ RoutePath it -> it.is(route) }, _) >> new DelegateResponse(statusCode: 307, location: 'https://cdn.io/blob', headers: [:])
        and:
        resp.status.code == 307

        when:
        resp = controller.handleGet0(route, request(HttpMethod.HEAD))
        then:
        0 * storage._
        1 * proxyService.handleHead({ RoutePath it -> it.is(route) }, _) >> new DelegateResponse(statusCode: 200, headers: [:])
        and:
        resp.status.code == 200
    }

    def 'should list the tags of an anonymous request from the registry'() {
        given:
        def storage = Mock(Storage)
        def proxyService = Mock(RegistryProxyService)
        def controller = new RegistryProxyController()
        controller.@storage = storage
        controller.@proxyService = proxyService
        and:
        def route = RoutePath.v2tokenlessPath('tags', 'docker.io', 'library/ubuntu', 'list')
        def body = '{"name":"library/ubuntu","tags":["latest"]}'

        when:
        def resp = controller.handleGet0(route, request(HttpMethod.GET))
        then:
        0 * storage._
        1 * proxyService.handleRequest(route, _) >> new DelegateResponse(statusCode: 200, body: body.bytes, headers: [:])
        and:
        resp.status.code == 200
        new String(resp.body() as byte[]) == body
    }

    def 'should serve a blob of a request with wave token from the cache'() {
        given:
        def storage = Mock(Storage)
        def proxyService = Mock(RegistryProxyService)
        def controller = new RegistryProxyController()
        controller.@storage = storage
        controller.@proxyService = proxyService
        and:
        def route = RoutePath.v2path('blobs', 'docker.io', 'library/ubuntu', 'sha256:abc', ContainerRequest.of(PlatformId.NULL), '1234')
        def blob = ZippedDigestStore.fromUncompressed('hello'.bytes, 'application/octet-stream', 'sha256:abc', 5)

        when:
        def resp = controller.handleGet0(route, request(HttpMethod.GET))
        then:
        1 * storage.getBlob(route.targetPath) >> Optional.of(blob)
        0 * proxyService._
        and:
        resp.status.code == 200
    }

    private HttpRequest request(HttpMethod method) {
        final headers = Mock(HttpHeaders) { asMap() >> [:] }
        return Mock(HttpRequest) {
            getMethod() >> method
            getHeaders() >> headers
            getPath() >> '/v2/library/ubuntu/manifests/latest'
        }
    }

    def 'should deny tag list on Wave own registries, with or without token'() {
        given:
        def controller = new RegistryProxyController()
        controller.@buildConfig = new BuildConfig(defaultBuildRepository: 'private.cr.seqera.io/wave/build', defaultCacheRepository: 'private.cr.seqera.io/wave/cache')

        when:
        controller.checkTagList(RoutePath.v2path('tags', 'private.cr.seqera.io', 'wave/build', 'list', ContainerRequest.of(PlatformId.NULL), '1234'))
        then:
        def e = thrown(DockerRegistryException)
        e.statusCode.code == 403
        e.message == "Listing tags of registry 'private.cr.seqera.io' is not allowed"

        when:
        controller.checkTagList(RoutePath.v2path('tags', 'quay.io', 'biocontainers/samtools', 'list', ContainerRequest.of(PlatformId.NULL), '1234'))
        then:
        noExceptionThrown()

        when:
        controller.checkTagList(RoutePath.v2path('manifests', 'private.cr.seqera.io', 'wave/build', 'abc', ContainerRequest.of(PlatformId.NULL), '1234'))
        then:
        noExceptionThrown()
    }
}
