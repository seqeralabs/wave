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

import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import java.util.regex.Pattern
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

import groovy.transform.CompileStatic
import groovy.util.logging.Slf4j
import io.seqera.random.LongRndKey
import io.seqera.wave.configuration.ContainerRequestConfig
import jakarta.inject.Inject
import jakarta.inject.Singleton
/**
 * Generate container request ids carrying a short HMAC signature, so that a pull with a token the
 * request store no longer holds can be told apart from one carrying a token that was never issued,
 * without keeping any state.
 *
 * A signed id packs the usual 48 random bits followed by a 14-bit signature into 12 base36 chars, the
 * same length as an unsigned hex id. The signature only selects an error message: it never grants
 * access, so a forged one gains nothing.
 *
 * @author Paolo Di Tommaso <paolo.ditommaso@gmail.com>
 */
@Slf4j
@Singleton
@CompileStatic
class ContainerTokenSigner {

    private static final int ID_LENGTH = 12

    private static final int MAC_BITS = 14

    private static final long MAC_MASK = (1L << MAC_BITS) - 1

    private static final long RND_LIMIT = 1L << 48

    private static final Pattern SIGNED_ID = ~/^[0-9a-z]{12}$/

    private static final byte[] CONTEXT = 'wave-container-token/v1'.getBytes(StandardCharsets.UTF_8)

    private final SecretKeySpec key

    @Inject
    ContainerTokenSigner(ContainerRequestConfig config) {
        this(config.signingKey)
    }

    ContainerTokenSigner(String secret) {
        this.key = secret ? new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), 'HmacSHA256') : null
        if( secret && secret.length() < 32 )
            log.warn "Container token signing key is shorter than 32 chars - use a longer random secret"
    }

    /**
     * @return A new container request id, signed when a signing key is configured
     */
    String newRequestId() {
        if( !key )
            return LongRndKey.rndHex()
        final rnd = LongRndKey.rndLong()
        final value = (rnd << MAC_BITS) | mac(rnd)
        return Long.toString(value, 36).padLeft(ID_LENGTH, '0')
    }

    /**
     * @param requestId The container request id, i.e. the container token
     * @return {@code true} when the id carries a valid signature, i.e. it was issued by this deployment
     */
    boolean isIssued(String requestId) {
        if( !key || !requestId || !SIGNED_ID.matcher(requestId).matches() )
            return false
        final value = Long.parseLong(requestId, 36)
        final rnd = value >>> MAC_BITS
        if( rnd <= 0 || rnd >= RND_LIMIT )
            return false
        return (value & MAC_MASK) == mac(rnd)
    }

    private long mac(long rnd) {
        final hmac = Mac.getInstance('HmacSHA256')
        hmac.init(key)
        hmac.update(CONTEXT)
        final out = hmac.doFinal(ByteBuffer.allocate(Long.BYTES).putLong(rnd).array())
        final int top = ((out[0] & 0xFF) << 8) | (out[1] & 0xFF)
        return (long) (top >>> (16 - MAC_BITS))
    }

}
