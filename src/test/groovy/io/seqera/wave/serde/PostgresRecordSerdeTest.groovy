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

package io.seqera.wave.serde

import spock.lang.Specification
import spock.lang.Unroll

import io.seqera.wave.service.mirror.MirrorResult
import io.seqera.wave.service.persistence.WaveBuildRecord
import io.seqera.wave.service.persistence.WaveContainerRecord
import io.seqera.wave.service.persistence.WaveScanRecord
import io.seqera.wave.service.persistence.postgres.Mapper

/**
 * Checks that the records in the Postgres {@code data} columns written by a deployed Wave
 * are read and written back unchanged, see {@link SerdeFixtures}.
 *
 * @author Paolo Di Tommaso <paolo.ditommaso@gmail.com>
 */
class PostgresRecordSerdeTest extends Specification {

    /**
     * Each table, the record type {@code PostgresPersistentService} reads from it and the
     * id field it adds from the {@code id} column, which is not written to {@code data}
     */
    static final Map<String,List> TABLES = [
            wave_build  : [WaveBuildRecord, 'buildId'],
            wave_request: [WaveContainerRecord, 'id'],
            wave_scan   : [WaveScanRecord, 'id'],
            wave_mirror : [MirrorResult, 'mirrorId'],
    ]

    static List<List> fixtures() {
        TABLES.collectMany { table, spec -> SerdeFixtures.list('postgres', table).collect { [table, it] } }
    }

    def 'should have a fixtures directory for each table and no other' () {
        expect:
        SerdeFixtures.stores('postgres') == TABLES.keySet().sort()
    }

    @Unroll
    def 'should read and write back #FILE.fileName' () {
        given:
        def (Class type, String idField) = TABLES[TABLE]
        def json = FILE.text

        when:
        def record = Mapper.fromJson(type, json, [(idField): FILE.fileName.toString()])
        def written = Mapper.toJson(record)

        then:
        SerdeFixtures.diff(SerdeFixtures.expected(FILE).text, written) == []

        where:
        [TABLE, FILE] << fixtures()
    }

}
