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

package io.seqera.wave.service.request

import spock.lang.Specification

import java.time.Duration
import java.time.Instant

import io.micronaut.test.extensions.spock.annotation.MicronautTest
import jakarta.inject.Inject

/**
 *
 * @author Munish Chouhan <munish.chouhan@seqera.io>
 */
@MicronautTest
class ContainerRequestExpiryStoreImplTest extends Specification {

    @Inject ContainerRequestExpiryStoreImpl store

    def 'should return entry key' () {
        expect:
        store.key0('foo') == 'wave-token-expiry/v1:foo'
    }

    def 'should round-trip an expiry through the store encoding' () {
        given:
        def expiration = Instant.parse('2026-09-01T13:42:05.831Z')

        when:
        store.put('tkn-1', new TokenData('tkn-1', expiration), Duration.ofDays(2))
        then:
        store.get('tkn-1') == new TokenData('tkn-1', expiration)

        when: 'an id that was never issued'
        def missing = store.get('tkn-2')
        then:
        missing == null
    }

}
