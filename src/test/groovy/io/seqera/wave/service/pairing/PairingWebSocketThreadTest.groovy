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

package io.seqera.wave.service.pairing

import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

import spock.lang.Specification

import io.micronaut.context.annotation.Property
import io.micronaut.context.annotation.Replaces
import io.micronaut.context.annotation.Requires
import io.micronaut.runtime.server.EmbeddedServer
import io.micronaut.test.extensions.spock.annotation.MicronautTest
import io.micronaut.websocket.WebSocketClient
import io.micronaut.websocket.WebSocketSession
import io.micronaut.websocket.annotation.ClientWebSocket
import io.micronaut.websocket.annotation.OnMessage
import io.micronaut.websocket.annotation.OnOpen
import io.netty.util.concurrent.FastThreadLocalThread
import io.seqera.service.pairing.LicenseValidator
import io.seqera.wave.service.license.LicenseManValidator
import jakarta.inject.Inject
import jakarta.inject.Singleton
import reactor.core.publisher.Flux

/**
 * The deployments size the event loop with {@code micronaut.netty.event-loops.default}, and Micronaut 5
 * runs websocket handlers on such an event loop unless {@code micronaut.server.redispatch-non-blocking-only}
 * is false. The license check on open makes a blocking HTTP call, which fails there
 */
@MicronautTest(environments = ['pairing-thread-test'])
@Property(name = 'micronaut.netty.event-loops.default.num-threads', value = '4')
class PairingWebSocketThreadTest extends Specification {

    static final LinkedBlockingQueue<Thread> LICENSE_CHECK_THREADS = new LinkedBlockingQueue<>()

    @Singleton
    @Requires(env = 'pairing-thread-test')
    @Replaces(LicenseManValidator)
    static class RecordingLicenseValidator implements LicenseValidator {
        @Override
        LicenseCheckResult checkToken(String token, String product) {
            LICENSE_CHECK_THREADS.offer(Thread.currentThread())
            return new LicenseCheckResult(id: 'license-1')
        }
    }

    @ClientWebSocket
    static abstract class TestPairingClient implements AutoCloseable {
        final LinkedBlockingQueue<String> messages = new LinkedBlockingQueue<>()

        @OnOpen
        void onOpen(WebSocketSession session) {}

        @OnMessage
        void onMessage(String message) { messages.offer(message) }
    }

    @Inject
    EmbeddedServer server

    def 'should check the license token off the event loop when a deployment sizes the event loop' () {
        given:
        def client = server.applicationContext.createBean(WebSocketClient, server.URL)
        def uri = "/pairing/tower/token/foo?endpoint=${URLEncoder.encode('http://tower.io', 'UTF-8')}"

        when:
        def ws = Flux.from(client.connect(TestPairingClient, uri)).blockFirst()
        def thread = LICENSE_CHECK_THREADS.poll(10, TimeUnit.SECONDS)

        then:
        thread != null
        !(thread instanceof FastThreadLocalThread)
        and: 'the pairing completes'
        ws.messages.poll(10, TimeUnit.SECONDS).contains('pairing-response')

        cleanup:
        ws?.close()
        client?.close()
    }
}
