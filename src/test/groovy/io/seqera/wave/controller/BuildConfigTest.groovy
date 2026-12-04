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

import java.time.Duration

import io.micronaut.context.ApplicationContext
import io.seqera.wave.api.SubmitContainerTokenRequest
import io.seqera.wave.configuration.BuildConfig

/**
 *
 * @author Paolo Di Tommaso <paolo.ditommaso@gmail.com>
 */
class BuildConfigTest extends Specification {

    def 'should return singularity image' () {
        given:
        BuildConfig config

        when:
        config = new BuildConfig(singularityImage: 'foo')
        then:
        config.singularityImage == 'foo'

        when:
        config = new BuildConfig(singularityImage: 'foo')
        then:
        config.singularityImage == 'foo'
    }

    def 'should not default the trusted timeout to less than the build timeout' () {
        given:
        def ctx = ApplicationContext.run()

        when:
        def config = ctx.getBean(BuildConfig)
        then:
        config.defaultTimeout == Duration.ofSeconds(900)
        config.trustedTimeout >= config.defaultTimeout

        cleanup:
        ctx.close()
    }

    def 'should return default conda layers image' () {
        given:
        def ctx = ApplicationContext.run()

        expect:
        ctx.getBean(BuildConfig).condasplitImage == 'public.cr.seqera.io/wave/condasplit:v5'

        cleanup:
        ctx.close()
    }

    def 'should return custom conda layers image' () {
        given:
        def ctx = ApplicationContext.run(['wave.build.condasplit-image': 'my.registry.io/wave/condasplit:v2'])

        expect:
        ctx.getBean(BuildConfig).condasplitImage == 'my.registry.io/wave/condasplit:v2'

        cleanup:
        ctx.close()
    }

    @Unroll
    def 'should validate build max duration' () {
        given:
        def config = new BuildConfig(defaultTimeout: Duration.ofMinutes(DEFAULT), trustedTimeout: Duration.ofMinutes(TRUSTED))
        expect:
        config.buildMaxDuration(new SubmitContainerTokenRequest(towerAccessToken: TOKEN, freeze: FREEZE)) == Duration.ofMinutes(EXPECTED)

        where:
        TOKEN       | FREEZE        | DEFAULT       | TRUSTED       | EXPECTED
        null        | false         | 5             | 10            | 5
        null        | true          | 5             | 10            | 5
        null        | true          | 5             | 1             | 5
        'xyz'       | false         | 5             | 10            | 5
        'xtz'       | true          | 5             | 10            | 10    // <-- pick "trusted" because both "freeze" and "token" are provided
        'xtz'       | true          | 20            | 10            | 20    // <-- pick "default" when it's greater than "trusted"
    }
}
