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
 * Covers the JWT heartbeat - see {@code JwtMonitor.check0} for why it refreshes directly.
 *
 * @author Munish Chouhan <munish.chouhan@seqera.io>
 */
class JwtMonitorTest extends Specification {

    private static JwtMonitor monitor(JwtAuthStore store, TowerClient client, JwtTimeStore timeStore) {
        new JwtMonitor(
                authStore: store,
                towerClient: client,
                jwtTimeStore: timeStore,
                requestConfig: new ContainerRequestConfig(cacheDuration: Duration.ofHours(36)) )
    }

    private static JwtAuth record(Instant createdAt) {
        new JwtAuth('key-1', 'https://tower.io', 'bearer-1', 'refresh-1', createdAt, createdAt)
    }

    def 'should refresh the token directly and re-arm the timer' () {
        given:
        def store = Mock(JwtAuthStore)
        def client = Mock(TowerClient)
        def timeStore = Mock(JwtTimeStore)
        def entry = record(Instant.now())

        when:
        monitor(store, client, timeStore).check0('key-1', Instant.now())

        then:
        1 * store.get('key-1') >> entry
        and: 'the refresh endpoint is called directly - no call carrying the expired access token'
        1 * client.refreshJwtToken('https://tower.io', entry)
        0 * client.userInfo(_, _, _)
        and:
        1 * timeStore.setRefreshTimer('key-1')
    }

    def 'should re-arm the timer even when the refresh fails' () {
        given:
        def store = Mock(JwtAuthStore)
        def client = Mock(TowerClient)
        def timeStore = Mock(JwtTimeStore)
        def entry = record(Instant.now())

        when:
        monitor(store, client, timeStore).check0('key-1', Instant.now())

        then:
        1 * store.get('key-1') >> entry
        1 * client.refreshJwtToken('https://tower.io', entry) >> { throw new RuntimeException('Platform down') }
        and: 'a transient Platform failure must not drop the record out of the rotation'
        1 * timeStore.setRefreshTimer('key-1')
        noExceptionThrown()
    }

    def 'should do nothing when the record has been retired' () {
        given:
        def store = Mock(JwtAuthStore)
        def client = Mock(TowerClient)
        def timeStore = Mock(JwtTimeStore)

        when: 'the record is absent, as it is once a finished run has been retired'
        monitor(store, client, timeStore).check0('key-1', Instant.now())

        then:
        1 * store.get('key-1') >> null
        and: 'the timer is not re-armed, so the record leaves the rotation for good'
        0 * client.refreshJwtToken(_, _)
        0 * timeStore.setRefreshTimer(_)
    }

    def 'should stop refreshing a record past its cache duration' () {
        given:
        def store = Mock(JwtAuthStore)
        def client = Mock(TowerClient)
        def timeStore = Mock(JwtTimeStore)
        def entry = record(Instant.now().minus(Duration.ofHours(37)))

        when:
        monitor(store, client, timeStore).check0('key-1', Instant.now())

        then:
        1 * store.get('key-1') >> entry
        and:
        0 * client.refreshJwtToken(_, _)
        0 * timeStore.setRefreshTimer(_)
    }

    def 'should skip a record that carries no refresh token' () {
        given:
        def store = Mock(JwtAuthStore)
        def client = Mock(TowerClient)
        def timeStore = Mock(JwtTimeStore)
        def now = Instant.now()
        def entry = new JwtAuth('key-1', 'https://tower.io', 'bearer-1', null, now, now)

        when:
        monitor(store, client, timeStore).check0('key-1', now)

        then:
        1 * store.get('key-1') >> entry
        and:
        0 * client.refreshJwtToken(_, _)
        0 * timeStore.setRefreshTimer(_)
    }

}
