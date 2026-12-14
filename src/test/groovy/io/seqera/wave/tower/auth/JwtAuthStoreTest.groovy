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

package io.seqera.wave.tower.auth

import spock.lang.Specification

import java.time.Instant

import io.micronaut.test.extensions.spock.annotation.MicronautTest
import io.seqera.wave.api.SubmitContainerTokenRequest
import io.seqera.wave.tower.PlatformId
import io.seqera.wave.tower.User
import jakarta.inject.Inject
/**
 *
 * @author Paolo Di Tommaso <paolo.ditommaso@gmail.com>
 */
@MicronautTest
class JwtAuthStoreTest extends Specification {

    @Inject
    JwtAuthStore store

    def 'should put and get jwt tokens' () {
        given:
        def now = Instant.now();
        and:
        def auth = new JwtAuth(
                'key-1234',
                'http://foo.com',
                'bearer-12345',
                'refresh-12345',
                now,
                now )
        when:
        store.store(auth)
        then:
        store.refresh(auth) == store.get(auth.key)
        and:
        with(store.get(auth.key)) {
            key == auth.key
            endpoint == auth.endpoint
            bearer == auth.bearer
            refresh == auth.refresh
            createdAt == auth.createdAt
            updatedAt >= auth.updatedAt
        }
    }

    def 'should return entry key' () {
        expect:
        store.key0('foo') == 'tower-jwt-store/v1:foo'
    }

    def 'should retire the record the submit path stored, keyed from the request identity' () {
        given: 'the record as the submit path stores it, keyed from the submitted request'
        def submitted = JwtAuth.of(new SubmitContainerTokenRequest(
                towerEndpoint: 'https://tower.io',
                towerAccessToken: 'tok-123',
                towerRefreshToken: 'refresh-1' ))
        store.storeIfAbsent(submitted)
        assert store.get(submitted.key)

        when: 'the watcher retires it, deriving the key from the run identity instead'
        def identity = new PlatformId(new User(id: 1, userName: 'foo'), 100L, 'tok-123', 'https://tower.io', 'wf-1')
        store.retire(JwtAuth.of(identity).key)

        then: 'the two derivations agree, so the record really is gone'
        store.get(submitted.key) == null
    }

}
