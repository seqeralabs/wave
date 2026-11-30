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

package io.seqera.wave.configuration

import spock.lang.Specification

import java.time.Duration

import io.micronaut.context.ApplicationContext
/**
 * @author Munish Chouhan <munish.chouhan@seqera.io>
 */
class RetentionConfigTest extends Specification {

    def 'should be disabled with the documented defaults'() {
        given:
        def ctx = ApplicationContext.run()

        when:
        def config = ctx.getBean(RetentionConfig)
        then: 'retention is off, so Wave behaves as it does today'
        !config.enabled
        and: 'only the pass mechanics are configured - a period belongs to an organisation'
        config.interval == Duration.ofHours(1)
        config.policyMaxAge == Duration.ofHours(24)
        config.batchSize == 1000

        cleanup:
        ctx.close()
    }

    def 'should read the configured pass settings'() {
        given:
        def ctx = ApplicationContext.run([
                'wave.retention.enabled'       : true,
                'wave.retention.interval'      : '15m',
                'wave.retention.policy-max-age': '2h',
                'wave.retention.batch-size'    : 50 ])

        when:
        def config = ctx.getBean(RetentionConfig)
        then:
        config.enabled
        config.interval == Duration.ofMinutes(15)
        config.policyMaxAge == Duration.ofHours(2)
        config.batchSize == 50

        cleanup:
        ctx.close()
    }

    def 'should not carry any retention period of its own'() {
        given:
        def ctx = ApplicationContext.run()

        when: 'reading a period that used to be configured here'
        ctx.getBean(RetentionConfig).build

        then: 'there is none - the period comes from the organisation'
        thrown(MissingPropertyException)

        cleanup:
        ctx.close()
    }

    def 'should fail to start naming the offending setting'() {
        when:
        def ctx = ApplicationContext.run([(SETTING): VALUE])
        ctx.getBean(RetentionConfig)
        then:
        def e = thrown(Exception)
        rootCause(e).message.contains(SETTING)

        cleanup:
        ctx?.close()

        where:
        SETTING                         | VALUE
        'wave.retention.interval'       | '-1m'
        'wave.retention.policy-max-age' | '0s'
    }

    def 'should reject a non positive batch size'() {
        when:
        def ctx = ApplicationContext.run(['wave.retention.batch-size': 0])
        ctx.getBean(RetentionConfig)
        then:
        def e = thrown(Exception)
        rootCause(e).message.contains('wave.retention.batch-size')

        cleanup:
        ctx?.close()
    }

    private static Throwable rootCause(Throwable e) {
        def result = e
        while( result.cause && result.cause != result )
            result = result.cause
        return result
    }

}
