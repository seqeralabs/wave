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

package io.seqera.wave.service.job

import io.seqera.data.workqueue.MessageLease
import io.seqera.wave.configuration.JobManagerConfig
import io.seqera.wave.configuration.SociConfig
import spock.lang.Specification

import java.nio.file.Path
import java.time.Duration
import java.time.Instant
import java.util.concurrent.TimeUnit
import java.util.function.BooleanSupplier

import com.github.benmanes.caffeine.cache.Cache
import com.github.benmanes.caffeine.cache.Caffeine
/**
 *
 * @author Munish Chouhan <munish.chouhan@seqera.io>
 */
class JobManagerTest extends Specification {

    def 'should keep the reserved slots out of the SOCI jobs'() {
        given:
        def config = new JobManagerConfig(maxRunningJobs: 20)
        def manager = new JobManager(config: config, sociConfig: new SociConfig(reservedJobs: 5))
        and:
        def soci = JobSpec.sociIndex('si-1', 'si-1', Instant.now(), Duration.ofMinutes(10), Path.of('/work'))
        def push = JobSpec.sociPush('sp-2', 'sp-2', Instant.now(), Duration.ofMinutes(10), Path.of('/work'))
        def build = JobSpec.build('bd-1', 'bd-1', Instant.now(), Duration.ofMinutes(10), Path.of('/work'))

        expect:
        manager.maxRunningJobs(soci) == 15
        manager.maxRunningJobs(push) == 15
        manager.maxRunningJobs(build) == 20
    }

    def 'processJob should handle valid TransferJobSpec'() {
        given:
        def jobService = Mock(JobService)
        def jobDispatcher = Mock(JobDispatcher)
        def config = new JobManagerConfig(graceInterval: Duration.ofMillis(1))
        def cache = Caffeine.newBuilder().build()
        def manager = new JobManager(jobService: jobService, dispatcher: jobDispatcher, config: config, debounceCache: cache)
        and:
        def jobSpec = JobSpec.transfer('foo', 'scheduler-1', Instant.now(), Duration.ofMinutes(10))

        when:
        def result = manager.processJob0(jobSpec)

        then:
        1 * jobService.status(jobSpec) >> JobState.completed(0, 'My job logs')
        1 * jobDispatcher.notifyJobCompletion(jobSpec, _)
        result
    }

    def 'processJob should handle exception for TransferJobSpec'() {
        given:
        def jobService = Mock(JobService)
        def jobDispatcher = Mock(JobDispatcher)
        def config = new JobManagerConfig(graceInterval: Duration.ofMillis(1))
        def cache = Caffeine.newBuilder().build()
        def manager = new JobManager(jobService: jobService, dispatcher: jobDispatcher, config: config, debounceCache: cache)
        and:
        def jobSpec = JobSpec.transfer('foo', 'scheduler-1', Instant.now(), Duration.ofMinutes(10))

        when:
        def result = manager.processJob(jobSpec)

        then:
        1 * jobService.status(jobSpec) >> { throw new RuntimeException('Error') }
        1 * jobDispatcher.notifyJobException(jobSpec, _)
        result
    }

    def 'processJob0 should timeout TransferJobSpec when duration exceeds max limit'() {
        given:
        def jobService = Mock(JobService)
        def jobDispatcher = Mock(JobDispatcher)
        def config = new JobManagerConfig(graceInterval: Duration.ofMillis(1))
        def cache = Caffeine.newBuilder().build()
        def manager = new JobManager(jobService: jobService, dispatcher: jobDispatcher, config:config, debounceCache: cache)
        and:
        def jobSpec = JobSpec.transfer('foo', 'scheduler-1', Instant.now() - Duration.ofMinutes(5), Duration.ofMinutes(2))

        when:
        def result = manager.processJob0(jobSpec)

        then:
        1 * jobService.status(jobSpec) >> JobState.running()
        1 * jobDispatcher.notifyJobTimeout(jobSpec)
        result
    }

    def 'processJob0 should requeue TransferJobSpec when duration is within limits'() {
        given:
        def jobService = Mock(JobService)
        def jobDispatcher = Mock(JobDispatcher)
        def config = new JobManagerConfig(graceInterval: Duration.ofMillis(1))
        def cache = Caffeine.newBuilder().build()
        def manager = new JobManager(jobService: jobService, dispatcher: jobDispatcher, config: config, debounceCache: cache)
        and:
        def jobSpec = JobSpec.transfer('foo', 'scheduler-1', Instant.now().minus(Duration.ofMillis(500)), Duration.ofMinutes(10))

        when:
        def result = manager.processJob0(jobSpec)

        then:
        1 * jobService.status(jobSpec) >> JobState.running()
        !result
    }

    def 'should validate unknown state cache' () {
        given:
        Cache<String,Instant> cache = Caffeine
                .newBuilder()
                .expireAfterWrite(Duration.ofMinutes(1))
                .build()
        and:
        def jobService = Mock(JobService)
        def manager = new JobManager(jobService: jobService)
        and:
        def job1 = new JobSpec('1', JobSpec.Type.Build, '1', '1', Instant.now(), Instant.now(), Duration.ofMinutes(1), Mock(Path))
        and:
        def PENDING = new JobState(JobState.Status.PENDING, null, null)
        def UNKNOWN = new JobState(JobState.Status.UNKNOWN, null, null)
        def FAILED = new JobState(JobState.Status.FAILED, null, null)
        def _100_ms = Duration.ofMillis(100)
        def _1_sec = Duration.ofSeconds(1)
        and:
        JobState result

        when:
        result = manager.state0(job1, _1_sec, cache)
        then:
        jobService.status(job1) >> PENDING
        and:
        result == PENDING
        cache.getIfPresent('1') == null

        // now return an unknown status
        when:
        result = manager.state0(job1, _100_ms, cache)
        then:
        jobService.status(job1) >> UNKNOWN
        and:
        result == UNKNOWN
        cache.getIfPresent('1') != null

        // the following state is pending, so unknown is cleared
        when:
        sleep 150
        result = manager.state0(job1, _100_ms, cache)
        then:
        jobService.status(job1) >> PENDING
        and:
        result == PENDING
        cache.getIfPresent('1') == null

        // now two unknown for longer than the grace period
        when:
        result = manager.state0(job1, _100_ms, cache)
        then:
        jobService.status(job1) >> UNKNOWN
        and:
        result == UNKNOWN
        cache.getIfPresent('1') != null

        when:
        sleep 150
        and:
        result = manager.state0(job1, _100_ms, cache)
        then:
        jobService.status(job1) >> UNKNOWN
        and:
        result == FAILED
        cache.getIfPresent('1') == null

    }

    def 'should keep the lease alive while the consumer runs'() {
        given:
        def lease = Mock(MessageLease)
        BooleanSupplier probe = null

        when:
        JobManager.keepAlive(lease)
        then:
        1 * lease.bindLiveness(_) >> { args -> probe = args[0] as BooleanSupplier }
        and:
        probe.getAsBoolean()
    }

    def 'should close the job queues on graceful shutdown'() {
        given:
        def pendingQueue = Mock(JobPendingQueue)
        def processingQueue = Mock(JobProcessingQueue)
        def config = new JobManagerConfig(drainTimeout: Duration.ofSeconds(5))
        def manager = new JobManager(config: config, pendingQueue: pendingQueue, processingQueue: processingQueue)

        when:
        manager.shutdownGracefully().toCompletableFuture().get(5, TimeUnit.SECONDS)

        then:
        1 * pendingQueue.close(Duration.ofSeconds(5))
        1 * processingQueue.close(Duration.ofSeconds(5))
    }

    def 'should give the job controller a deadline before the watchdog'() {
        expect:
        JobManager.DEADLINE_FACTOR < JobManager.WATCHDOG_FACTOR
    }
}
