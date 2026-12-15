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
import spock.lang.Unroll

import io.seqera.wave.configuration.SsrfConfig

class RegistryHostGuardTest extends Specification {

    /**
     * Lets the local stub server through: it listens on the loopback address, which the guard rejects
     */
    static class StubAllowingGuard extends RegistryHostGuard {
        final List<String> stubHosts

        StubAllowingGuard(List<String> stubHosts) {
            super(new SsrfConfig(ssrfProtectionEnabled: true))
            this.stubHosts = stubHosts
        }

        @Override
        protected void checkHost(String host) {
            if( host in stubHosts )
                return
            super.checkHost(host)
        }
    }

    /**
     * Resolves every host to the given address and records the names it was asked to resolve
     */
    static class RecordingGuard extends RegistryHostGuard {
        final List<String> resolved = []
        final byte[] address

        RecordingGuard(List<Integer> address) {
            super(new SsrfConfig(ssrfProtectionEnabled: true))
            this.address = address as byte[]
        }

        @Override
        protected InetAddress[] resolve(String host) {
            resolved << host
            return [InetAddress.getByAddress(host, address)] as InetAddress[]
        }
    }

    static private RegistryHostGuard guard(boolean enabled) {
        new RegistryHostGuard(new SsrfConfig(ssrfProtectionEnabled: enabled))
    }

    @Unroll
    def 'should reject the internal host #uri' () {
        when:
        guard(true).checkUri(new URI(uri))

        then:
        def e = thrown(SecurityException)
        e.message == 'Invalid registry hostname'

        where:
        uri << [
                'https://127.0.0.1:8080/v2/',
                'http://localhost/v2/',
                'https://10.0.0.1:8080/v2/',
                'https://172.16.0.1/v2/',
                'https://192.168.1.1/v2/',
                'https://169.254.169.254/v2/',
                'https://169.254.170.2/v2/',
                'https://[::1]/v2/',
                'https://[fd00:ec2::254]/v2/',
                'https://169.254.169.254.nip.io/v2/',
                'https://0:8080/v2/',
                'https://0.0/v2/',
                // rejected by SsrfValidator since lib-util-net 0.2.1
                'https://[::]/v2/',
                'https://100.64.0.1/v2/',
                'https://100.100.100.200/v2/',
                'https://100.127.255.255/v2/',
                'https://198.18.0.1/v2/',
                'https://240.0.0.1/v2/',
                'https://255.255.255.255/v2/',
                'https://[64:ff9b::a00:1]/v2/',
                'https://[2002:a00:1::]/v2/',
                'http://169.254.169.254/latest/meta-data/iam/security-credentials/',
        ]
    }

    def 'should reject a host that does not resolve' () {
        when:
        guard(true).checkUri(new URI('https://registry.invalid/v2/'))

        then:
        def e = thrown(SecurityException)
        e.message == 'Invalid registry hostname'
    }

    def 'should resolve the host as the URI spells it, like the HTTP client' () {
        given:
        def guard = new RecordingGuard([1, 1, 1, 1])

        when:
        guard.checkUri(new URI('http://Rebind.Attacker.Example./x'))

        then:
        guard.resolved == ['Rebind.Attacker.Example.']
    }

    def 'should reject a host whose resolved address is internal' () {
        given:
        def guard = new RecordingGuard([10, 0, 0, 1])

        when:
        guard.checkUri(new URI('http://Rebind.Attacker.Example./x'))

        then:
        def e = thrown(SecurityException)
        e.message == 'Invalid registry hostname'
        guard.resolved == ['Rebind.Attacker.Example.']
    }

    def 'should reject a URI without host' () {
        when:
        guard(true).checkUri(new URI('https:///v2/'))

        then:
        thrown(SecurityException)
    }

    @Unroll
    def 'should allow the public host #uri' () {
        when:
        guard(true).checkUri(new URI(uri))

        then:
        noExceptionThrown()

        where:
        uri << [
                'https://quay.io/v2/',
                // next to the shared address space 100.64.0.0/10
                'https://100.63.255.255/v2/',
                'https://100.128.0.1/v2/',
                // next to the benchmarking range 198.18.0.0/15
                'https://198.17.255.255/v2/',
                'https://198.20.0.1/v2/',
        ]
    }

    def 'should not check hosts when protection is disabled' () {
        when:
        guard(false).checkUri(new URI('https://169.254.169.254/v2/'))

        then:
        noExceptionThrown()
    }

    def 'should provide no URI check when protection is disabled' () {
        expect:
        guard(false).uriCheck() == null
    }

    def 'should provide a URI check when protection is enabled' () {
        when:
        guard(true).uriCheck().accept(new URI('https://169.254.169.254/v2/'))

        then:
        def e = thrown(SecurityException)
        e.message == 'Invalid registry hostname'
    }
}
