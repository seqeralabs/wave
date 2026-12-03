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

import spock.lang.PendingFeature
import spock.lang.Specification
import spock.lang.Unroll

import io.seqera.wave.service.mirror.MirrorResult
import io.seqera.wave.service.persistence.WaveBuildRecord
import io.seqera.wave.service.persistence.WaveContainerRecord
import io.seqera.wave.service.persistence.WaveScanRecord
import io.seqera.wave.service.persistence.postgres.Mapper

/**
 * Checks that the records in the Postgres {@code data} columns written by a deployed Wave
 * are read and written back unchanged, see {@link SerdeFixtures}. A new table must be added
 * to {@link #TABLES}: nothing fails when it is missing.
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

    /*
     * 33 stage {@code wave_mirror} rows from 2025-05-26 store {@code platform} as an object,
     * and master fails to read them with {@code Cannot construct instance of ContainerPlatform}.
     * The fixture is kept outside {@code postgres/} so the directory check above still holds
     * TODO link the follow-up ticket
     */
    @PendingFeature
    def 'should read a mirror record with the platform stored as an object' () {
        given:
        def file = SerdeFixtures.ROOT.resolve('pending/wave_mirror-platform-object.json')

        when:
        def record = Mapper.fromJson(MirrorResult, file.text, [mirrorId: 'pending'])

        then:
        record.platform.toString() == 'linux/amd64'
    }

}
