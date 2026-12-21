/*
 *  Wave, containers provisioning service
 *  Copyright (c) 2023-2024, Seqera Labs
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

package io.seqera.wave.core

import spock.lang.Specification
import spock.lang.Unroll

import java.time.Instant

import io.seqera.wave.exception.NotFoundException
import io.seqera.wave.service.persistence.WaveContainerRecord
import io.seqera.wave.service.request.ContainerRequest
import io.seqera.wave.service.request.ContainerRequestService
/**
 *
 * @author Paolo Di Tommaso <paolo.ditommaso@gmail.com>
 */
class RouteHandlerTest extends Specification {

    @Unroll
    def 'should match manifests route #PATH'() {

        when:
        def matcher = RouteHandler.ROUTE_PATHS.matcher(PATH)
        then:
        matcher.matches() == MATCHES
        and:
        MATCHES ? matcher.group(2) == TYPE : true
        MATCHES ? matcher.group(1) == NAME : true
        MATCHES ? matcher.group(3) == REFERENCE : true

        where:
        PATH                                        | MATCHES   | NAME                  | REFERENCE     | TYPE
        '/v2/hello-world/manifests/latest'          | true      | 'hello-world'         | 'latest'      | 'manifests'
        '/v2/library/hello-world/manifests/latest'  | true      | 'library/hello-world' | 'latest'      | 'manifests'
        '/v1/library/hello-world/manifests/latest'  | false     | null                  | null          | 'manifests'
        '/v2/library/hello-world/foo/latest'        | false     | null                  | null          | 'manifests'
        '/v2/foo:bar/manifests/latest'              | false     | null                  | null          | 'manifests'
        and:
        '/v2/hello-world/blobs/latest'              | true      | 'hello-world'         | 'latest'      | 'blobs'
        '/v2/library/hello-world/blobs/latest'      | true      | 'library/hello-world' | 'latest'      | 'blobs'
        '/v1/library/hello-world/blobs/latest'      | false     | null                  | null          | 'blobs'
        '/v2/library/hello-world/foo/latest'        | false     | null                  | null          | 'blobs'
        '/v2/foo:bar/manifests/latest'              | false     | null                  | null          | 'blobs'
        and:
        '/v2/hello-world/manifests/sha256'          | true      | 'hello-world'         | 'sha256'      | 'manifests'
        '/v2/hello-world/manifests/sha256:975f4b14f326b05db86e16de00144f9c12257553bba9484fed41f9b6f2257800' | true  | 'hello-world' | 'sha256:975f4b14f326b05db86e16de00144f9c12257553bba9484fed41f9b6f2257800' | 'manifests'
        and:
        '/v2/wt/abc123/library/hello-world/blobs/latest' | true | 'abc123/library/hello-world'  | 'latest' | 'blobs'
        '/v2/wt/abc/123/library/hello-world/blobs/latest'| true | 'abc/123/library/hello-world' | 'latest' | 'blobs'
    }

    @Unroll
    def 'should get manifests route #PATH'() {
        given:
        def tokenService = Mock(ContainerRequestService)
        
        when:
        def route = new RouteHandler(tokenService).parse(PATH)
        then:
        route == ROUTE
        route.tokenless
        route.path == ROUTE.path
        and:
        0 * tokenService.getRequest(_) >> null
        
        where:
        PATH                                        | ROUTE
        '/v2/hello-world/manifests/latest'          | RoutePath.v2tokenlessPath('manifests', 'docker.io', 'hello-world', 'latest')
        '/v2/library/hello-world/manifests/latest'  | RoutePath.v2tokenlessPath('manifests', 'docker.io', 'library/hello-world', 'latest')
        and:
        '/v2/hello-world/blobs/latest'              | RoutePath.v2tokenlessPath('blobs', 'docker.io', 'hello-world', 'latest')
        '/v2/library/hello-world/blobs/latest'      | RoutePath.v2tokenlessPath('blobs', 'docker.io', 'library/hello-world', 'latest')
        and:
        '/v2/github.io/biocontainers/biocontainers/manifests/v1.1'          | RoutePath.v2tokenlessPath('manifests', 'github.io', 'biocontainers/biocontainers', 'v1.1')
    }

    def 'should throw bad not found exception' () {
        given:
        def tokenService = Mock(ContainerRequestService)

        when:
        new RouteHandler(tokenService).parse(PATH)
        then:
        thrown(NotFoundException)

        where:
        PATH                                        | _
        '/v1/library/hello-world/manifests/latest'  | _
        '/v2/library/hello-world/foo/latest'        | _
        '/v2/foo:bar/blobs/latest'                  | _
        and:
        '/v1/library/hello-world/blobs/latest'      | _
        '/v2/library/hello-world/foo/latest'        | _
        '/v2/foo:bar/blobs/latest'                  | _

    }

    @Unroll
    def 'should find container name via token service' () {
        given:
        def tokenService = Mock(ContainerRequestService)

        when:
        def route = new RouteHandler(tokenService).parse(REQ_PATH)
        then:
        1 * tokenService.getRequest(ROUTE_TKN) >> ContainerRequest.of(containerImage: REQ_IMAGE)
        and: 'a served pull must not pay for the persisted-record lookup'
        0 * tokenService.loadContainerRecord(_)
        and:
        route.image == ROUTE_IMAGE
        route.type == ROUTE_TYPE
        route.registry == ROUTE_REG
        route.reference == ROUTE_REF
        route.path == ROUTE_PATH

        where:
        REQ_IMAGE                                   | REQ_PATH                                                      | ROUTE_REG     | ROUTE_TKN     | ROUTE_TYPE    | ROUTE_IMAGE                       | ROUTE_REF         | ROUTE_PATH
        'ubuntu:latest'                             | '/v2/wt/a1/library/ubuntu/manifests/latest'                   | 'docker.io'   | 'a1'          | 'manifests'   | 'library/ubuntu'                  | 'latest'          | '/v2/library/ubuntu/manifests/latest'
        'canonical/ubuntu:latest'                   | '/v2/wt/b2/canonical/ubuntu/manifests/latest'                 | 'docker.io'   | 'b2'          | 'manifests'   | 'canonical/ubuntu'                | 'latest'          | '/v2/canonical/ubuntu/manifests/latest'
        'quay.io/canonical/ubuntu:latest'           | '/v2/wt/c3/canonical/ubuntu/manifests/latest'                 | 'quay.io'     | 'c3'          | 'manifests'   | 'canonical/ubuntu'                | 'latest'          | '/v2/canonical/ubuntu/manifests/latest'
        'biocontainers/biocontainers:v1.2.0_cv1'    | '/v2/wt/d4/biocontainers/biocontainers/blobs/v1.2.0_cv1'      | 'docker.io'   | 'd4'          | 'blobs'       | 'biocontainers/biocontainers'     | 'v1.2.0_cv1'      | '/v2/biocontainers/biocontainers/blobs/v1.2.0_cv1'
        'my_host:2000/canonical/ubuntu:latest'      | '/v2/wt/e5/canonical/ubuntu/blobs/latest'                     | 'my_host:2000'| 'e5'          | 'blobs'       | 'canonical/ubuntu'                | 'latest'          | '/v2/canonical/ubuntu/blobs/latest'

    }

    def 'should report an unknown token when no record exists' () {
        given:
        def tokenService = Mock(ContainerRequestService)

        when:
        new RouteHandler(tokenService).parse('/v2/wt/a1/library/ubuntu/manifests/latest')
        then:
        1 * tokenService.getRequest('a1') >> null
        1 * tokenService.loadContainerRecord('a1') >> null
        and:
        def e = thrown(NotFoundException)
        e.message == "Unknown Wave container for token 'a1'"
    }

    def 'should still report a 404 when the record lookup fails' () {
        given:
        def tokenService = Mock(ContainerRequestService)

        when:
        new RouteHandler(tokenService).parse('/v2/wt/a1/library/ubuntu/manifests/latest')
        then:
        1 * tokenService.getRequest('a1') >> null
        1 * tokenService.loadContainerRecord('a1') >> { throw new RuntimeException('Connection pool exhausted') }
        and: 'a database outage must not turn the 404 into a 500'
        def e = thrown(NotFoundException)
        e.message == "Unknown Wave container for token 'a1'"
    }

    @Unroll
    def 'should report a lapsed token, quoting the expiry only once it has passed' () {
        given:
        def tokenService = Mock(ContainerRequestService)
        def record = Mock(WaveContainerRecord) { getExpiration() >> EXPIRATION }

        when:
        new RouteHandler(tokenService).parse('/v2/wt/a1/library/ubuntu/manifests/latest')
        then:
        1 * tokenService.getRequest('a1') >> null
        1 * tokenService.loadContainerRecord('a1') >> record
        and:
        def e = thrown(NotFoundException)
        e.message == MESSAGE

        where:
        EXPIRATION                                  | MESSAGE
        Instant.parse('2026-09-01T13:42:05.831Z')   | "Wave container token 'a1' is no longer valid - expired at 2026-09-01T13:42:05.831Z"
        and: 'an absent expiry must not print a null timestamp'
        null                                        | "Wave container token 'a1' is no longer valid"
        and: 'a request that left the store early must not be given an expiry that has not arrived'
        Instant.now().plusSeconds(3600)             | "Wave container token 'a1' is no longer valid"
    }

    @Unroll
    def 'should reject proxy pull for durable freeze/mirror requests' () {
        given:
        def tokenService = Mock(ContainerRequestService)

        when:
        new RouteHandler(tokenService).parse(REQ_PATH)
        then:
        1 * tokenService.getRequest(TOKEN) >> REQUEST
        and:
        def e = thrown(NotFoundException)
        // the error must point the caller to the direct image reference
        e.message.contains(IMAGE)

        where:
        REQ_PATH                                      | TOKEN | IMAGE                       | REQUEST
        '/v2/wt/a1/library/ubuntu/manifests/latest'   | 'a1'  | 'quay.io/org/ubuntu:1.0'    | ContainerRequest.of(containerImage: 'quay.io/org/ubuntu:1.0', freeze: true)
        '/v2/wt/b2/library/ubuntu/blobs/latest'       | 'b2'  | 'quay.io/org/ubuntu:1.0'    | ContainerRequest.of(containerImage: 'quay.io/org/ubuntu:1.0', type: ContainerRequest.Type.Mirror)
    }

    static final String HEX = 'a' * 64

    @Unroll
    def 'should accept token manifest/blob request #REQ_PATH' () {
        given:
        def tokenService = Mock(ContainerRequestService)

        when:
        def route = new RouteHandler(tokenService).parse(REQ_PATH)
        then:
        1 * tokenService.getRequest('t1') >> ContainerRequest.of(containerImage: REQ_IMAGE)
        and:
        route.reference == REQ_PATH.tokenize('/').last()

        where:
        REQ_IMAGE                  | REQ_PATH
        'quay.io/org/ubuntu:1.0'   | '/v2/wt/t1/org/ubuntu/manifests/1.0'
        'quay.io/org/ubuntu:1.0'   | "/v2/wt/t1/org/ubuntu/manifests/sha256:${HEX}"
        'quay.io/org/ubuntu:1.0'   | "/v2/wt/t1/org/ubuntu/manifests/sha512:${HEX}${HEX}"
        'quay.io/org/ubuntu:1.0'   | "/v2/wt/t1/org/ubuntu/blobs/sha256:${HEX}"
        'quay.io/org/ubuntu'       | '/v2/wt/t1/org/ubuntu/manifests/latest'
        "quay.io/org/ubuntu@sha256:${HEX}" | "/v2/wt/t1/org/ubuntu/manifests/sha256:${HEX}"
    }

    @Unroll
    def 'should reject token manifest request #REQ_PATH' () {
        given:
        def tokenService = Mock(ContainerRequestService)

        when:
        new RouteHandler(tokenService).parse(REQ_PATH)
        then:
        1 * tokenService.getRequest('t1') >> ContainerRequest.of(containerImage: REQ_IMAGE)
        and:
        thrown(NotFoundException)

        where:
        REQ_IMAGE                  | REQ_PATH
        'quay.io/org/ubuntu:1.0'   | '/v2/wt/t1/org/ubuntu/manifests/2.0'
        'quay.io/org/ubuntu:1.0'   | '/v2/wt/t1/org/ubuntu/manifests/sha256:abc/../x'
        'quay.io/org/ubuntu:1.0'   | '/v2/wt/t1/org/ubuntu/manifests/sha256:short'
        'quay.io/org/ubuntu:1.0'   | "/v2/wt/t1/org/ubuntu/manifests/sha256:${HEX}/extra"
        'quay.io/org/ubuntu:1.0'   | '/v2/wt/t1/org/ubuntu/manifests/1.0/extra'
        'quay.io/org/ubuntu:1.0'   | "/v2/wt/t1/org/ubuntu/manifests/SHA256:${HEX}"
        'quay.io/org/ubuntu'       | '/v2/wt/t1/org/ubuntu/manifests/22.04'
        "quay.io/org/ubuntu@sha256:${HEX}" | '/v2/wt/t1/org/ubuntu/manifests/latest'
        'quay.io/org/ubuntu:1.0'   | '/v2/wt/t1/org/other/manifests/1.0'
    }

}
