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

package io.seqera.wave.core

import spock.lang.Specification

import io.seqera.wave.auth.RegistryCredentials
import io.seqera.wave.auth.RegistryCredentialsProvider
import io.seqera.wave.proxy.DelegateResponse
import io.seqera.wave.proxy.ProxyCache

/**
 * Verify the 'wave.capabilities.credentials-federation' flag gates proxy-pull credential injection.
 *
 * @author Gavin Elder
 */
class RegistryProxyServiceCredentialsTest extends Specification {

    def 'should not inject credentials when federation disabled'() {
        given:
        def provider = Mock(RegistryCredentialsProvider)
        def service = new RegistryProxyService()
        service.@credentialsProvider = provider
        service.@credentialsFederation = false
        and:
        def route = Mock(RoutePath)

        when:
        def result = service.getCredentials(route)

        then:
        0 * provider.getCredentials(_, _)
        and:
        result == null
    }

    def 'should inject credentials when federation enabled'() {
        given:
        def provider = Mock(RegistryCredentialsProvider)
        def creds = Mock(RegistryCredentials)
        def service = new RegistryProxyService()
        service.@credentialsProvider = provider
        service.@credentialsFederation = true
        and:
        def route = Mock(RoutePath)

        when:
        def result = service.getCredentials(route)

        then:
        1 * provider.getCredentials(route, _) >> creds
        and:
        result == creds
    }

    def 'should not inject credentials for a request without wave token'() {
        given:
        def provider = Mock(RegistryCredentialsProvider)
        def service = new RegistryProxyService()
        service.@credentialsProvider = provider
        service.@credentialsFederation = true
        and:
        def route = RoutePath.v2tokenlessPath('manifests', 'docker.io', 'library/ubuntu', 'latest')

        when:
        def result = service.getCredentials(route)

        then:
        0 * provider.getCredentials(_, _)
        and:
        result == null
    }

    def 'should not use the proxy cache for an anonymous blob'() {
        given:
        def cache = Mock(ProxyCache) { getEnabled() >> true }
        def service = Spy(RegistryProxyService)
        service.@cache = cache
        and:
        def route = RoutePath.v2tokenlessPath('blobs', 'docker.io', 'library/ubuntu', 'sha256:abc')
        def resp = new DelegateResponse(statusCode: 307, location: 'https://cdn.io/blob', headers: [:])

        when:
        def result = service.handleRequest(route, [:])
        then:
        1 * service.handleRequest0(route, [:]) >> resp
        0 * cache.getOrCompute(*_)
        and:
        result == resp
    }

}
