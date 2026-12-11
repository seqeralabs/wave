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

import io.micronaut.test.extensions.spock.annotation.MicronautTest
import io.seqera.wave.configuration.ContainerRequestConfig
import jakarta.inject.Inject
/**
 *
 * @author Paolo Di Tommaso <paolo.ditommaso@gmail.com>
 */
@MicronautTest
class JwtStopStoreTest extends Specification {

    @Inject
    JwtStopStore store

    @Inject
    ContainerRequestConfig requestConfig

    def 'should mark a jwt record as stopped' () {
        expect:
        !store.isStopped('key-1')

        when:
        store.stop('key-1')
        then:
        store.isStopped('key-1')
        and:
        !store.isStopped('key-2')
    }

    def 'should keep the mark as long as a record can be refreshed' () {
        expect:
        store.key0('foo') == 'tower-jwt-stop/v1:foo'
        store.getDuration() == requestConfig.cacheDuration
    }

}
