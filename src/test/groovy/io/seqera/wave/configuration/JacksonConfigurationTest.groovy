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

package io.seqera.wave.configuration

import java.time.Duration
import java.time.Instant

import io.micronaut.json.JsonMapper
import io.micronaut.test.extensions.spock.annotation.MicronautTest
import io.seqera.wave.api.BuildStatusResponse
import io.seqera.wave.api.ContainerStatus
import io.seqera.wave.api.ContainerStatusResponse
import io.seqera.wave.api.SubmitContainerTokenRequest
import jakarta.inject.Inject
import spock.lang.Specification
import tools.jackson.databind.DeserializationFeature
import tools.jackson.databind.MapperFeature
import tools.jackson.databind.ObjectMapper
import tools.jackson.databind.cfg.DateTimeFeature
import tools.jackson.databind.cfg.EnumFeature

/**
 * Micronaut 5 builds its mapper on Jackson 3, whose defaults change the JSON Wave writes and
 * reject payloads it used to accept. The {@code jackson} block of application.yml restores the
 * Jackson 2 behaviour; Micronaut ignores an unknown key, so these checks catch a misspelled one.
 */
@MicronautTest(startApplication = false)
class JacksonConfigurationTest extends Specification {

    @Inject
    JsonMapper mapper

    @Inject
    ObjectMapper objectMapper

    static class Primitive {
        int count
    }

    def 'should write responses as Micronaut 4 did'() {
        given:
        def start = Instant.parse('2026-11-30T10:15:30.123Z')
        def resp = new BuildStatusResponse('b1', BuildStatusResponse.Status.COMPLETED, start, Duration.ofSeconds(90, 5_000_000), true)

        expect: 'declaration order, ISO instants and durations as seconds'
        new String(mapper.writeValueAsBytes(resp)) ==
                '{"id":"b1","status":"COMPLETED","startTime":"2026-11-30T10:15:30.123Z","duration":90.005000000,"succeeded":true}'
    }

    def 'should set #feature as Jackson 2 did'() {
        expect:
        objectMapper.isEnabled(feature) == enabled

        where:
        feature                                            | enabled
        DateTimeFeature.WRITE_DATES_AS_TIMESTAMPS          | false
        DateTimeFeature.WRITE_DURATIONS_AS_TIMESTAMPS      | true
        // not in application.yml: Jackson 2 and Jackson 3 both default it to true
        DateTimeFeature.ADJUST_DATES_TO_CONTEXT_TIME_ZONE  | true
        MapperFeature.SORT_PROPERTIES_ALPHABETICALLY       | false
        MapperFeature.USE_GETTERS_AS_SETTERS               | true
        MapperFeature.ALLOW_FINAL_FIELDS_AS_MUTATORS       | true
        MapperFeature.DETECT_PARAMETER_NAMES               | false
        MapperFeature.FIX_FIELD_NAME_UPPER_CASE_PREFIX     | false
        DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES | false
        DeserializationFeature.FAIL_ON_TRAILING_TOKENS     | false
        // not in application.yml: Micronaut turns it off, and newer Nextflow clients rely on that
        DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES  | false
        EnumFeature.READ_ENUMS_USING_TO_STRING             | false
        EnumFeature.WRITE_ENUMS_USING_TO_STRING            | false
    }

    def 'should read enums by name'() {
        expect:
        mapper.readValue('{"id":"c1","status":"DONE"}'.bytes, ContainerStatusResponse).status == ContainerStatus.DONE
    }

    def 'should ignore request fields Wave does not know'() {
        expect:
        mapper.readValue('{"containerImage":"ubuntu:24.04","fieldFromANewerClient":true}'.bytes, SubmitContainerTokenRequest).containerImage == 'ubuntu:24.04'
    }

    def 'should read a null primitive and trailing content leniently'() {
        expect:
        mapper.readValue('{"count":null}'.bytes, Primitive).count == 0
        mapper.readValue('{"count":1} x'.bytes, Primitive).count == 1
    }
}
