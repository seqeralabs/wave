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

package io.seqera.wave.controller

import spock.lang.Specification
import spock.lang.Unroll

import io.micronaut.context.annotation.Property
import io.micronaut.http.HttpRequest
import io.micronaut.http.HttpStatus
import io.micronaut.http.client.HttpClient
import io.micronaut.http.client.exceptions.HttpClientResponseException
import io.micronaut.http.client.annotation.Client
import io.micronaut.test.annotation.MockBean
import io.micronaut.test.extensions.spock.annotation.MicronautTest
import io.seqera.service.pairing.PairingServiceImpl
import jakarta.inject.Inject
import jakarta.inject.Singleton
import io.seqera.service.pairing.PairingRecord
import io.seqera.service.pairing.PairingService
import io.seqera.wave.api.PackagesSpec
import io.seqera.wave.auth.RegistryAuth
import io.seqera.wave.auth.RegistryInfo
import io.seqera.wave.auth.RegistryLookupService
import io.seqera.wave.auth.RegistryLookupServiceImpl
import io.seqera.wave.api.SubmitContainerTokenRequest
import io.seqera.wave.api.SubmitContainerTokenResponse
import io.seqera.wave.tower.User
import io.seqera.wave.tower.auth.JwtAuth
import io.seqera.wave.tower.client.GetUserInfoResponse
import io.seqera.wave.tower.client.TowerClient
import static io.seqera.service.pairing.PairingService.TOWER_SERVICE

/**
 * Push and cache targets chosen by a logged-in caller can't be on Wave's own registries
 */
@MicronautTest
@Property(name='wave.build.repo', value='wave-own.example.com/wave/build')
@Property(name='wave.build.cache', value='wave-own.example.com/wave/cache')
@Property(name='wave.build.public-repo', value='community.wave-own.example.com/library')
@Property(name='wave.proxy.deny-registries', value='169.254.169.254')
class OwnRegistryTargetHttpTest extends Specification {

    static final String ENDPOINT = 'http://tower.nf'
    static final String TOKEN = '12345'
    static final String REFRESH = '2'

    @Inject
    @Client('/')
    HttpClient client

    @MockBean(RegistryLookupServiceImpl)
    RegistryLookupService mockLookup(RegistryLookupServiceImpl real) {
        return new RegistryLookupService() {
            @Override
            RegistryInfo lookup(String name) {
                // Wave's own test hosts are answered locally, all the others are looked up as usual
                name.endsWith('wave-own.example.com')
                        ? new RegistryInfo(name, new URI("https://$name"), new RegistryAuth(new URI("https://$name/token"), name, RegistryAuth.Type.Bearer))
                        : real.lookup(name)
            }
        }
    }

    @MockBean(PairingServiceImpl)
    PairingService mockPairingService() {
        Stub(PairingService) {
            getPairingRecord(TOWER_SERVICE, ENDPOINT) >> new PairingRecord('tower', ENDPOINT)
        }
    }

    @MockBean(TowerClient)
    TowerClient mockTowerClient() {
        Stub(TowerClient) {
            userInfo(ENDPOINT, JwtAuth.of(ENDPOINT, TOKEN, REFRESH)) >> new GetUserInfoResponse(user: new User(id: 1))
        }
    }

    private SubmitContainerTokenRequest req(Map args) {
        new SubmitContainerTokenRequest([
                towerAccessToken: TOKEN, towerRefreshToken: REFRESH, towerEndpoint: ENDPOINT,
                containerImage: 'docker.io/library/alpine:3.20'] + args)
    }

    private def post(SubmitContainerTokenRequest r) {
        client.toBlocking().exchange(HttpRequest.POST('/v1alpha2/container', r), SubmitContainerTokenResponse)
    }

    @Unroll
    def 'should refuse mirror target #TARGET' () {
        when:
        post(req(mirror: true, buildRepository: TARGET))
        then:
        def e = thrown(HttpClientResponseException)
        e.status == HttpStatus.BAD_REQUEST
        e.message.contains('Mirror registry not allowed')

        where:
        TARGET << [
                'wave-own.example.com/sectest',
                'wave-own.example.com',
                'WAVE-OWN.example.com./x',
                'wave-own.example.com:443/x',
                'community.wave-own.example.com/library/x',
                'community.wave-own.example.com',
                '169.254.169.254/x']
    }

    @Unroll
    def 'should refuse custom #FIELD on own registry #TARGET' () {
        when:
        post(req(containerImage: null, containerFile: 'RlJPTSBhbHBpbmU6My4yMAo=', (FIELD): TARGET))
        then:
        def e = thrown(HttpClientResponseException)
        e.status == HttpStatus.BAD_REQUEST
        e.message.contains('repository not allowed')

        where:
        FIELD             | TARGET
        'buildRepository' | 'wave-own.example.com/sectest'
        'buildRepository' | 'WAVE-OWN.example.com./x'
        'buildRepository' | 'community.wave-own.example.com/library/x'
        'buildRepository' | '169.254.169.254/x'
        'cacheRepository' | 'wave-own.example.com/sectest'
        'cacheRepository' | 'wave-own.example.com:443/x'
        'cacheRepository' | '169.254.169.254/x'
    }

    def 'should accept mirror to another registry' () {
        expect:
        post(req(mirror: true, dryRun: true, buildRepository: 'quay.io/foo')).status() == HttpStatus.OK
    }

    def 'should accept a freeze build without custom repository' () {
        expect:
        post(req(containerImage: null, freeze: true, dryRun: true, packages: new PackagesSpec(type: 'CONDA', channels: ['conda-forge'], entries: ['salmon']))).status() == HttpStatus.OK
    }

    def 'should accept a request without custom repository' () {
        expect:
        post(req(dryRun: true)).status() == HttpStatus.OK
    }

    def 'should accept custom repositories on another registry' () {
        expect:
        post(req(containerImage: null, containerFile: 'RlJPTSBhbHBpbmU6My4yMAo=', dryRun: true,
                buildRepository: 'quay.io/foo/bar', cacheRepository: 'quay.io/foo/cache')).status() == HttpStatus.OK
    }
}
