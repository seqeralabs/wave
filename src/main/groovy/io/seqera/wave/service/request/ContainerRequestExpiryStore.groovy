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

import java.time.Duration

/**
 * Define the persistence operations for the expiry of a container request.
 *
 * An entry outlives the request it describes, so that a pull arriving after the grant lapsed can be
 * told apart from one carrying a token that was never issued.
 *
 * @author Munish Chouhan <munish.chouhan@seqera.io>
 */
interface ContainerRequestExpiryStore {

    void put(String key, TokenData expiry, Duration ttl)

    TokenData get(String key)

}
