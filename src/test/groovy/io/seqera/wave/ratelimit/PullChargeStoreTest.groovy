/*
 *  Wave, containers provisioning service
 *  Copyright (c) 2023-2026, Seqera Labs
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

package io.seqera.wave.ratelimit

import spock.lang.Specification

import io.micronaut.test.extensions.spock.annotation.MicronautTest
import io.seqera.wave.core.RoutePath
import jakarta.inject.Inject
/**
 *
 * @author Paolo Di Tommaso <paolo.ditommaso@gmail.com>
 */
@MicronautTest
class PullChargeStoreTest extends Specification {

    @Inject PullChargeStore store

    static final String DIGEST = 'sha256:53641cd209a4fecfc68e21a99871ce8c6920b2e7502df0a20671c6fccc73a7c6'
    static final String OTHER = 'sha256:1111111111111111111111111111111111111111111111111111111111111111'

    static RoutePath route(String token, String digest=DIGEST) {
        RoutePath.v2path('manifests', 'docker.io', 'library/hello-world', digest, null, token)
    }

    def 'should return entry key' () {
        expect:
        PullChargeStore.chargeKey(route('abc')) == "abc/$DIGEST"
    }

    def 'should charge only the first pull of a digest through a token' () {
        given:
        def token = UUID.randomUUID().toString()

        expect: 'the first pull is charged'
        store.mustCharge(route(token))

        when:
        store.charged(route(token))
        then: 'the next pulls of the same digest through the same token are not'
        !store.mustCharge(route(token))
        and: 'another digest through the same token is'
        store.mustCharge(route(token, OTHER))
        and: 'the same digest through another token is'
        store.mustCharge(route(UUID.randomUUID().toString()))
    }

    def 'should always charge a pull not made through a token' () {
        when:
        store.charged(route(null))
        then:
        store.mustCharge(route(null))
    }

}
