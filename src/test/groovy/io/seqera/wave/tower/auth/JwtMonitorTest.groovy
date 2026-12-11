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

import java.time.Duration
import java.time.Instant

import io.seqera.wave.configuration.ContainerRequestConfig
import io.seqera.wave.tower.client.TowerClient
/**
 *
 * @author Paolo Di Tommaso <paolo.ditommaso@gmail.com>
 */
class JwtMonitorTest extends Specification {

    def 'should refresh an active jwt record and re-arm its timer' () {
        given:
        def now = Instant.now()
        def entry = new JwtAuth('key-1', 'https://tower.io', 'bearer', 'refresh', now, now)
        def authStore = Mock(JwtAuthStore)
        def timeStore = Mock(JwtTimeStore)
        def stopStore = Mock(JwtStopStore)
        def client = Mock(TowerClient)
        def monitor = new JwtMonitor(authStore: authStore, jwtTimeStore: timeStore, jwtStopStore: stopStore, towerClient: client,
                requestConfig: new ContainerRequestConfig(cacheDuration: Duration.ofHours(36)))

        when:
        monitor.check0('key-1', now)
        then:
        1 * authStore.get('key-1') >> entry
        1 * stopStore.isStopped('key-1') >> false
        1 * client.userInfo('https://tower.io', entry, true)
        1 * timeStore.setRefreshTimer('key-1')
    }

    def 'should stop refreshing a jwt record when its workflow has completed' () {
        given:
        def now = Instant.now()
        def entry = new JwtAuth('key-1', 'https://tower.io', 'bearer', 'refresh', now, now)
        def authStore = Mock(JwtAuthStore)
        def timeStore = Mock(JwtTimeStore)
        def stopStore = Mock(JwtStopStore)
        def client = Mock(TowerClient)
        def monitor = new JwtMonitor(authStore: authStore, jwtTimeStore: timeStore, jwtStopStore: stopStore, towerClient: client,
                requestConfig: new ContainerRequestConfig(cacheDuration: Duration.ofHours(36)))

        when:
        monitor.check0('key-1', now)
        then:
        1 * authStore.get('key-1') >> entry
        1 * stopStore.isStopped('key-1') >> true
        and: 'no refresh and the timer is not re-armed, so the record drops out of the monitor'
        0 * client._
        0 * timeStore.setRefreshTimer(_)
    }

    def 'should stop refreshing a jwt record past its deadline' () {
        given:
        def now = Instant.now()
        def entry = new JwtAuth('key-1', 'https://tower.io', 'bearer', 'refresh', now.minus(Duration.ofHours(37)), now)
        def authStore = Mock(JwtAuthStore)
        def timeStore = Mock(JwtTimeStore)
        def stopStore = Mock(JwtStopStore)
        def client = Mock(TowerClient)
        def monitor = new JwtMonitor(authStore: authStore, jwtTimeStore: timeStore, jwtStopStore: stopStore, towerClient: client,
                requestConfig: new ContainerRequestConfig(cacheDuration: Duration.ofHours(36)))

        when:
        monitor.check0('key-1', now)
        then:
        1 * authStore.get('key-1') >> entry
        1 * stopStore.isStopped('key-1') >> false
        0 * client._
        0 * timeStore.setRefreshTimer(_)
    }

}
