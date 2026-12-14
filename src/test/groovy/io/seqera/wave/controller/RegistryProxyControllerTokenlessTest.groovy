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

import io.seqera.wave.configuration.BuildConfig
import io.seqera.wave.core.RoutePath
import io.seqera.wave.exception.DockerRegistryException
import io.seqera.wave.service.request.ContainerRequest
import io.seqera.wave.tower.PlatformId

/**
 * Verify requests without a Wave token cannot reach the registries Wave owns
 */
class RegistryProxyControllerTokenlessTest extends Specification {

    RegistryProxyController controller

    def setup() {
        controller = new RegistryProxyController()
        controller.@buildConfig = new BuildConfig(defaultBuildRepository: 'private.cr.seqera.io/wave/build', defaultCacheRepository: 'cache.seqera.io/wave/cache')
        controller.@denyRegistries = ['169.254.169.254', ' Metadata.Google.Internal ']
    }

    def 'should deny a request without wave token to registry #REGISTRY'() {
        given:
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
        and:
        'private.cr.seqera.io.'     | _     // trailing dot
        'PRIVATE.CR.SEQERA.IO'      | _     // upper case
        'Cache.Seqera.io.'          | _     // both, cache repository
    }

    def 'should allow request #ROUTE'() {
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

    def 'should deny a tag list for a wave registry even with a token'() {
        given:
        def route = RoutePath.v2path('tags', 'private.cr.seqera.io', 'wave/build', 'list', ContainerRequest.of(PlatformId.NULL), '1234')

        when:
        controller.checkTagListRoute(route)
        then:
        def e = thrown(DockerRegistryException)
        e.statusCode.code == 403
        e.error == 'DENIED'
        e.message == "Tag listing is not allowed for registry 'private.cr.seqera.io'"
    }

    def 'should allow a tag list #ROUTE'() {
        when:
        controller.checkTagListRoute(ROUTE)
        then:
        noExceptionThrown()

        where:
        ROUTE << [
            // tag listing of any other registry is unaffected
            RoutePath.v2tokenlessPath('tags', 'docker.io', 'library/ubuntu', 'list'),
            RoutePath.v2path('tags', 'quay.io', 'biocontainers/samtools', 'list', ContainerRequest.of(PlatformId.NULL), '1234'),
            // a manifest of the wave registry is not a tag list, the token-less check covers it
            RoutePath.v2path('manifests', 'private.cr.seqera.io', 'wave/build', 'abc', ContainerRequest.of(PlatformId.NULL), '1234'),
        ]
    }

    def 'should still deny the wave registry when no deny list is configured'() {
        given:
        controller.@denyRegistries = null

        when:
        controller.checkTokenlessRoute(RoutePath.v2tokenlessPath('manifests', 'private.cr.seqera.io', 'wave/build', 'latest'))
        then:
        thrown(DockerRegistryException)

        when:
        controller.checkTokenlessRoute(RoutePath.v2tokenlessPath('manifests', 'docker.io', 'library/ubuntu', 'latest'))
        then:
        noExceptionThrown()
    }

    def 'should keep a cached blob redirect token-less'() {
        given:
        def route = RoutePath.v2tokenlessPath('blobs', 'docker.io', 'library/ubuntu', 'sha256:abc')

        when:
        def target = RegistryProxyController.redirectRoute('docker://quay.io/v2/foo/bar/blobs/sha256:xyz', route)
        then:
        target.tokenless
        target.registry == 'quay.io'
        target.image == 'foo/bar'
        target.reference == 'sha256:xyz'
        target.path == '/v2/foo/bar/blobs/sha256:xyz'

        when:
        target = RegistryProxyController.redirectRoute('docker://quay.io/v2/foo/bar/blobs/sha256:xyz', RoutePath.v2path('blobs', 'docker.io', 'library/ubuntu', 'sha256:abc', ContainerRequest.of(PlatformId.NULL), '1234'))
        then:
        !target.tokenless
    }
}
