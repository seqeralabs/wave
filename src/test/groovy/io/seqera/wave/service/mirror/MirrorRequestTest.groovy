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

package io.seqera.wave.service.mirror

import spock.lang.Specification

import java.nio.file.Path
import java.time.Instant

import io.seqera.wave.api.Visibility
import io.seqera.wave.core.ContainerPlatform
import io.seqera.wave.tower.PlatformId
import io.seqera.wave.tower.RecordOwner
import io.seqera.wave.tower.User

/**
 *
 * @author Paolo Di Tommaso <paolo.ditommaso@gmail.com>
 */
class MirrorRequestTest extends Specification {

    def 'should create mirror request' () {
        when:
        def ts = Instant.now()
        def req = MirrorRequest.create(
                'docker.io/foo:latest',
                'quay.io/foo:latest',
                'sha256:12345',
                ContainerPlatform.DEFAULT,
                Path.of('/workspace'),
                '{json config}',
                'sc-123',
                ts,
                'utc',
                Mock(PlatformId)
        )
        then:
        req.mirrorId
        req.sourceImage == 'docker.io/foo:latest'
        req.targetImage == 'quay.io/foo:latest'
        req.digest == 'sha256:12345'
        req.platform == ContainerPlatform.DEFAULT
        req.workDir == Path.of("/workspace/${req.mirrorId}")
        req.authJson == '{json config}'
        req.creationTime >= ts
        req.creationTime <= Instant.now()
        req.scanId == 'sc-123'
        req.creationTime == ts
        req.offsetId == 'utc'
    }

    def 'should not render the registry credentials' () {
        given:
        def req = MirrorRequest.create(
                'docker.io/foo:latest',
                'quay.io/foo:latest',
                'sha256:12345',
                ContainerPlatform.DEFAULT,
                Path.of('/workspace'),
                '{"auths":{"quay.io":{"auth":"c2VjcmV0"}}}',
                'sc-123',
                Instant.now(),
                'utc',
                null
        )

        expect:
        !req.toString().contains('c2VjcmV0')
        req.toString().contains('quay.io/foo:latest')
    }

    def 'should key a mirror by its tenant' () {
        given:
        def target = 'quay.io/foo:latest'
        def alice = new PlatformId(new User(id: 1), 100, null, 'http://foo.com')
        def bob = new PlatformId(new User(id: 2), 200, null, 'http://foo.com')

        expect: 'a public mirror keeps the bare target image'
        request(target, alice, null).stateKey() == target
        request(target, alice, Visibility.PUBLIC).stateKey() == target
        request(target, null, null).stateKey() == target

        and: 'a private one is keyed by its tenant, so two workspaces never share a record'
        request(target, alice, Visibility.PRIVATE).stateKey() == "${RecordOwner.of(alice).tenant()}/$target"
        request(target, bob, Visibility.PRIVATE).stateKey() != request(target, alice, Visibility.PRIVATE).stateKey()
        request(target, alice, Visibility.PRIVATE).stateKey() != request(target, alice, null).stateKey()
    }

    private static MirrorRequest request(String target, PlatformId identity, String visibility) {
        MirrorRequest.create(
                'docker.io/foo:latest',
                target,
                'sha256:12345',
                ContainerPlatform.DEFAULT,
                Path.of('/workspace'),
                '{json config}',
                'sc-123',
                Instant.now(),
                'utc',
                identity,
                visibility )
    }

}
