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

package io.seqera.wave.service.persistence.postgres.data

import java.time.Instant

import io.micronaut.data.annotation.Query
import io.micronaut.data.jdbc.annotation.JdbcRepository
import io.micronaut.data.model.Pageable
import io.micronaut.data.model.query.builder.sql.Dialect
import io.micronaut.data.repository.CrudRepository
/**
 * Define a repository interface for {@link RequestRow} objects
 *
 * @author Paolo Di Tommaso <paolo.ditommaso@gmail.com>
 */
@JdbcRepository(dialect = Dialect.POSTGRES)
interface RequestRepository extends CrudRepository<RequestRow, String> {

    @Query('''
        UPDATE wave_request
        SET 
            data = data || jsonb_build_object('sourceDigest', to_jsonb(:source), 'waveDigest', to_jsonb(:target))
        WHERE
            id = :id
    ''')
    void updateContainerDigests(String id, String source, String target)

    @Query('''
        UPDATE wave_request
        SET
            data = data || jsonb_build_object('expiration', to_jsonb(:expiration))
        WHERE
            id = :id
    ''')
    void updateContainerExpiration(String id, String expiration)

    // oldest first, so a bounded retention pass always makes progress from the far end
    List<String> findIdByOrgKeyAndCreatedAtLessThanOrderByCreatedAt(String orgKey, Instant createdAt, Pageable pageable)

    // every organisation holding requests, not a page of them: a fixed page would never reach the
    // ones sorting last. A row with no organisation never matches.
    List<String> findDistinctOrgKeyByOrgKeyIsNotNull()

    long deleteByIdIn(Collection<String> ids)
}
