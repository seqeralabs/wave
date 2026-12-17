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

package io.seqera.wave.auth

import spock.lang.Specification
import spock.lang.Unroll
/**
 *
 * @author Paolo Di Tommaso <paolo.ditommaso@gmail.com>
 */
class RegistryInfoTest extends Specification {

    def 'should populate registry info' () {
        when:
        def uri1 = new URI('http://my.docker.io/v2')
        def reg1 = new RegistryInfo('docker.io', uri1, new RegistryAuth(uri1, 'foo', RegistryAuth.Type.Basic))
        then:
        reg1.name == 'docker.io'
        reg1.host == new URI('http://my.docker.io')
        reg1.auth.realm == uri1
        reg1.auth.service == 'foo'
        reg1.auth.type == RegistryAuth.Type.Basic
        reg1.auth.endpoint == new URI('http://my.docker.io/v2?service=foo')
    }

    @Unroll
    def 'should connect to the host of the endpoint #endpoint' () {
        when:
        def uri = new URI(endpoint)
        def info = new RegistryInfo('registry.example', uri, new RegistryAuth(uri))

        then:
        info.host == new URI(host)

        where:
        endpoint                                                                    | host
        'https://quay.io/v2/'                                                       | 'https://quay.io'
        'https://quay.io:5000/v2/'                                                  | 'https://quay.io:5000'
        'https://[::1]:5000/v2/'                                                    | 'https://[::1]:5000'
        // the decoded authority would be '10.0.0.1:8080/@registry.example' and '169.254.169.254/latest/meta-data/?@registry.example'
        'https://10.0.0.1%3A8080%2F@registry.example/v2/'                           | 'https://registry.example'
        'https://169.254.169.254%2Flatest%2Fmeta-data%2F%3F@registry.example/v2/'   | 'https://registry.example'
    }

    def 'should reject an endpoint without a valid host name' () {
        when:
        def uri = new URI('https://my_registry:5000/v2/')
        new RegistryInfo('my_registry:5000', uri, new RegistryAuth(uri))

        then:
        thrown(IllegalArgumentException)
    }

    def 'should implement equals and hashcode' () {
        given:
        def uri1 = new URI('http://my.docker.io/v2')
        def reg1 = new RegistryInfo('docker.io', uri1, new RegistryAuth(uri1, 'foo', RegistryAuth.Type.Basic))
        and:
        def uri2 = new URI('http://my.docker.io/v2')
        def reg2 = new RegistryInfo('docker.io', uri2, new RegistryAuth(uri2, 'foo', RegistryAuth.Type.Basic))
        and:
        def uri3 = new URI('http://my.quay.io/v2')
        def reg3 = new RegistryInfo('quay.io', uri2, new RegistryAuth(uri3, 'foo', RegistryAuth.Type.Basic))

        expect:
        reg1 == reg2
        reg1 != reg3
        and:
        reg1.hashCode() == reg2.hashCode()
        reg1.hashCode() != reg3.hashCode()
    }
}
