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

package io.seqera.wave.service.cleanup

import spock.lang.Specification

import java.nio.file.Files
import java.time.Duration
import java.time.Instant

import io.seqera.wave.service.job.JobSpec

/**
 *
 * @author Paolo Di Tommaso <paolo.ditommaso@gmail.com>
 */
class CleanupServiceTest extends Specification {

    def 'should validate cleanup entry' () {
        given:
        def service = Spy(new CleanupServiceImpl())

        when:
        service.cleanupEntry('job:foo')
        then:
        1 * service.cleanupJob0('foo') >> {}

        when:
        service.cleanupEntry('dir:/some/data/dir')
        then:
        1 * service.cleanupDir0('/some/data/dir') >> {}

        when:
        service.cleanupEntry('scanid:foo:bar')
        then:
        1 * service.cleanupScanId0('foo:bar') >> {}
    }

    def 'should delete the credentials and schedule the work dir deletion' () {
        given:
        def folder = Files.createTempDirectory('test')
        def config = Files.createFile(folder.resolve('config.json'))
        and:
        def store = Mock(CleanupStore)
        def strategy = Mock(CleanupStrategy)
        def service = new CleanupServiceImpl(store: store, config: new CleanupConfig(succeededDuration: Duration.ofMinutes(30)), cleanupStrategy: strategy)
        and:
        def job = JobSpec.build('build-1', 'op-1', Instant.now(), Duration.ofMinutes(5), folder)

        when:
        service.cleanupJob(job, 0)
        then:
        1 * strategy.shouldCleanup(0) >> true
        and:
        1 * store.add('job:op-1', _)
        1 * store.add("dir:${folder}".toString(), _)
        and:
        !Files.exists(config)

        cleanup:
        folder?.deleteDir()
    }

    def 'should delete the credentials even when the cleanup strategy retains the work dir' () {
        given:
        def folder = Files.createTempDirectory('test')
        def config = Files.createFile(folder.resolve('config.json'))
        def containerFile = Files.createFile(folder.resolve('Containerfile'))
        and:
        def store = Mock(CleanupStore)
        def strategy = Mock(CleanupStrategy)
        def service = new CleanupServiceImpl(store: store, config: new CleanupConfig(), cleanupStrategy: strategy)
        and:
        def job = JobSpec.build('build-1', 'op-1', Instant.now(), Duration.ofMinutes(5), folder)

        when:
        service.cleanupJob(job, 1)
        then:
        1 * strategy.shouldCleanup(1) >> false
        and:
        0 * store.add(_, _)
        and:
        !Files.exists(config)
        Files.exists(containerFile)

        cleanup:
        folder?.deleteDir()
    }

    def 'should not fail cleaning up a job without a work dir' () {
        given:
        def store = Mock(CleanupStore)
        def strategy = Mock(CleanupStrategy)
        def service = new CleanupServiceImpl(store: store, config: new CleanupConfig(succeededDuration: Duration.ofMinutes(30)), cleanupStrategy: strategy)
        and:
        def job = JobSpec.multiBuild('multi-1', 'op-1', Instant.now(), Duration.ofMinutes(5))

        when:
        service.cleanupJob(job, 0)
        then:
        1 * strategy.shouldCleanup(0) >> true
        and:
        0 * store.add(_, _)
        and:
        noExceptionThrown()
    }
}
