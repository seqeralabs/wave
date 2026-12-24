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

import io.seqera.wave.configuration.ContainerRequestConfig
/**
 *
 * @author Paolo Di Tommaso <paolo.ditommaso@gmail.com>
 */
class ContainerTokenSignerTest extends Specification {

    static final String KEY = 'a-test-signing-key-of-at-least-32-chars'

    def 'should issue signed ids of the same length as unsigned ones' () {
        given:
        def signer = new ContainerTokenSigner(KEY)

        when:
        def ids = (1..1000).collect { signer.newRequestId() }

        then:
        ids.every { it ==~ /[0-9a-z]{12}/ }
        ids.every { signer.isIssued(it) }
        ids.toSet().size() == ids.size()
    }

    def 'should reject ids not signed with the same key' () {
        given:
        def signer = new ContainerTokenSigner(KEY)
        def other = new ContainerTokenSigner('another-signing-key-of-at-least-32-chars')

        when:
        def ids = (1..1000).collect { other.newRequestId() }

        then: 'a 14-bit signature lets through about one random id in 16k'
        ids.count { signer.isIssued(it) } < 5
    }

    def 'should reject a tampered id' () {
        given:
        def signer = new ContainerTokenSigner(KEY)
        def id = signer.newRequestId()
        def last = id[-1] == '0' ? '1' : '0'

        expect:
        !signer.isIssued(id[0..-2] + last)
    }

    def 'should reject malformed ids' () {
        given:
        def signer = new ContainerTokenSigner(KEY)

        expect:
        !signer.isIssued(ID)

        where:
        ID << [null, '', 'abc', 'zzzzzzzzzzzzz', 'ABCDEF123456', 'abc-def.1234', '000000000000', 'zzzzzzzzzzzz']
    }

    def 'should issue plain hex ids and recognise none when no key is set' () {
        given:
        def signed = new ContainerTokenSigner(KEY).newRequestId()

        expect:
        for( def signer : [new ContainerTokenSigner((String) null), new ContainerTokenSigner('')] ) {
            def id = signer.newRequestId()
            assert id ==~ /[0-9a-f]{12}/
            assert !signer.isIssued(id)
            assert !signer.isIssued(signed)
        }
    }

    def 'should read the key from the config' () {
        given:
        def config = new ContainerRequestConfig(signingKey: KEY)

        expect:
        new ContainerTokenSigner(KEY).isIssued(new ContainerTokenSigner(config).newRequestId())
    }

    def 'should not print the signing key' () {
        expect:
        !new ContainerRequestConfig(signingKey: KEY, watcherDelay: Duration.ofSeconds(5)).toString().contains(KEY)
    }
}
