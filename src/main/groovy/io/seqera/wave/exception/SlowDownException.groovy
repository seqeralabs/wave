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

package io.seqera.wave.exception

import java.time.Duration

import groovy.transform.CompileStatic

/**
 * Thrown when a caller exceeds one of Wave's rate limits. It's reported as HTTP 429
 *
 * @author : jorge <jorge.aguilera@seqera.io>
 *
 */
@CompileStatic
class SlowDownException extends WaveException implements HttpError{

    /**
     * How long the caller should wait before retrying, sent as the {@code Retry-After} header.
     * {@code null} when unknown
     */
    final Duration retryAfter

    SlowDownException(String message) {
        this(message, null)
    }

    SlowDownException(String message, Duration retryAfter) {
        super(message)
        this.retryAfter = retryAfter
    }

}
