/*
 *  Wave, containers provisioning service
 *  Copyright (c) 2026, Seqera Labs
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

package io.seqera.wave.auth

import spock.lang.Specification

import io.micronaut.context.annotation.Property
import io.micronaut.test.annotation.MockBean
import io.micronaut.test.extensions.spock.annotation.MicronautTest
import io.seqera.wave.configuration.SsrfConfig
import jakarta.inject.Inject

@MicronautTest
@Property(name = 'wave.security.ssrf-protection.enabled', value = 'true')
@Property(name = 'wave.httpclient.retry.delay', value = '10ms')
@Property(name = 'wave.httpclient.retry.attempts', value = '3')
class RegistryLookupServiceSsrfTest extends Specification {

    /** Fails to resolve every host, like a DNS outage */
    static class UnresolvingGuard extends RegistryHostGuard {
        int checks

        UnresolvingGuard() {
            super(new SsrfConfig(ssrfProtectionEnabled: true))
        }

        @Override
        protected void checkHost(String host) throws UnknownHostException {
            checks++
            throw new UnknownHostException(host)
        }
    }

    UnresolvingGuard unresolvingGuard = new UnresolvingGuard()

    @MockBean(RegistryHostGuard)
    RegistryHostGuard hostGuard() {
        unresolvingGuard
    }

    @Inject
    RegistryLookupService lookupService

    def 'should retry a registry host that does not resolve' () {
        when:
        lookupService.lookup('quay.io')

        then:
        thrown(UnknownHostException)
        and:
        unresolvingGuard.checks == 3
    }
}
