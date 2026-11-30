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

package io.seqera.wave.service.retention

import java.time.Clock
import java.time.DateTimeException
import java.time.Duration
import java.time.Instant
import java.util.function.Consumer
import java.util.function.Predicate

import groovy.transform.CompileStatic
import groovy.util.logging.Slf4j
import io.micronaut.context.annotation.Requires
import io.micronaut.core.annotation.Nullable
import io.seqera.wave.configuration.RetentionConfig
import io.seqera.wave.configuration.RetentionEnabled
import io.seqera.wave.service.logs.BuildLogService
import io.seqera.wave.service.persistence.PersistenceService
import io.seqera.wave.service.persistence.RecordType
import io.seqera.wave.service.scan.ContainerScanService
import jakarta.annotation.PostConstruct
import jakarta.inject.Inject
import jakarta.inject.Singleton
/**
 * Implements the retention of the Wave records and of the objects they reference.
 *
 * Artifacts are removed before the row that points at them, so an interrupted pass leaves an
 * orphaned row that the next pass collects, rather than an object nothing refers to any more.
 *
 * @author Munish Chouhan <munish.chouhan@seqera.io>
 */
@Slf4j
@Requires(bean = RetentionEnabled)
@Singleton
@CompileStatic
class RetentionServiceImpl implements RetentionService {

    @Inject
    private RetentionConfig config

    @Inject
    private PersistenceService persistenceService

    @Nullable
    @Inject
    private BuildLogService buildLogService

    @Nullable
    @Inject
    private ContainerScanService scanService

    @Inject
    private RetentionPolicyStore policyStore

    // replaced by the tests so the pass budget does not depend on wall time
    private Clock clock = Clock.systemUTC()

    @PostConstruct
    private void init() {
        if( !buildLogService )
            log.warn "Data retention is not removing BUILD records - the build service is disabled, so their logs and Conda locks cannot be deleted"
        if( !scanService )
            log.warn "Data retention is not removing SCAN records - the scan service is disabled, so their reports cannot be deleted"
    }

    @Override
    long purge() {
        // bound the pass well inside the lease held by the cron, so it cannot still be running
        // when the lease expires and a second replica starts its own pass
        final deadline = Instant.now(clock).plus(config.interval.dividedBy(2))
        long count = 0
        // a type whose artifact service is absent is left alone: dropping the row would strand its
        // objects in the bucket with nothing left to name them
        if( buildLogService )
            count += purgeType(RecordType.BUILD, slice(deadline, 4), id -> buildLogService.deleteArtifacts(id))
        count += purgeType(RecordType.REQUEST, slice(deadline, 3), null)
        count += purgeType(RecordType.MIRROR, slice(deadline, 2), null)
        if( scanService )
            count += purgeType(RecordType.SCAN, slice(deadline, 1), id -> scanService.deleteReports(id), id -> scanService.getScanState(id) != null)
        return count
    }

    /**
     * Remove the records of one type, one organisation at a time, each on the period that
     * organisation set in Platform.
     *
     * Only organisations that actually hold records of this type are considered, and one with no
     * usable period is skipped rather than deleted under a guess: a period Wave has not been told
     * recently may since have been raised, and a deletion cannot be undone.
     */
    protected long purgeType(RecordType type, Instant deadline, @Nullable Consumer<String> artifacts, @Nullable Predicate<String> inUse=null) {
        long count = 0
        int skipped = 0
        for( String orgKey : persistenceService.findOrgKeys(type, config.batchSize) ) {
            if( !Instant.now(clock).isBefore(deadline) ) {
                log.warn "Retention ran out of time on ${type} records - the organisations behind this point go on the next run"
                break
            }
            final period = policyStore.periodOf(orgKey)
            if( period == null || !cutoffOf(period) ) {
                skipped++
                continue
            }
            count += purge0(type, orgKey, period, deadline, artifacts, inUse)
        }
        if( skipped )
            log.debug "Retention skipped ${skipped} organisation(s) holding ${type} records - no period set, or none seen within ${config.policyMaxAge}"
        return count
    }

    /**
     * The instant a record of that age would have been created, or null when the period is so long
     * that the instant does not exist.
     *
     * A period set beyond the range of {@link Instant} means the organisation keeps its data for
     * longer than there is time to measure, which is "keep everything" - so nothing is selected.
     * Without this one organisation's value would abort the pass for every other organisation.
     */
    protected Instant cutoffOf(Duration period) {
        try {
            return Instant.now(clock).minus(period)
        }
        catch( ArithmeticException | DateTimeException e ) {
            return null
        }
    }

    /**
     * Give each type its own share of what is left of the pass, so a type that cannot drain within
     * the budget does not starve the ones behind it. Time a type leaves unused rolls over.
     */
    protected Instant slice(Instant deadline, int remaining) {
        final now = Instant.now(clock)
        final left = Duration.between(now, deadline)
        return left.isNegative() ? now : now.plus(left.dividedBy(remaining))
    }

    /**
     * Remove every record of one type past its period, a batch at a time until the type is drained
     * or the deadline is reached. Draining within the pass is what keeps retention converging: one
     * batch per run caps removals at a rate a busy type can outrun.
     */
    protected long purge0(RecordType type, String orgKey, Duration period, Instant deadline, @Nullable Consumer<String> artifacts, @Nullable Predicate<String> inUse=null) {
        final before = cutoffOf(period)
        long total = 0
        long orphaned = 0
        int kept = 0
        boolean complete = false
        while( Instant.now(clock) < deadline ) {
            // the query is oldest first from offset zero, so a record left in place comes back at
            // the head of the next batch: widen the batch by what was kept, or it blocks the queue
            final int limit = config.batchSize + kept
            final ids = persistenceService.findIdsOlderThan(type, orgKey, before, limit)
            if( !ids ) {
                complete = true
                break
            }
            final List<String> due = inUse ? ids.findAll { !inUse.test(it) } : ids
            kept = ids.size() - due.size()
            if( due ) {
                final failed = deleteArtifacts0(type, artifacts, due)
                if( failed && failed==due.size() ) {
                    // not one bad record but a broken dependency: retrying the rest of the pass would
                    // only orphan every object it touches, so leave the rows for the next run
                    log.error "Retention could not delete the artifacts of any ${type} record - abandoning this pass, ${total} record(s) removed so far"
                    return total
                }
                orphaned += failed
                total += persistenceService.deleteByIds(type, due)
            }
            if( ids.size() < limit ) {
                complete = true
                break
            }
        }
        if( kept )
            log.debug "Retention kept ${kept} ${type} record(s) still in use - they go on a later pass"
        if( total )
            log.info "Retention removed ${total} ${type} record(s) of '${orgKey}' older than ${period}"
        if( !complete )
            log.warn "Retention stopped early on ${type} records of '${orgKey}' - more remain past ${period}, continuing on the next run"
        if( orphaned )
            log.warn "Retention removed ${orphaned} ${type} record(s) whose artifacts could not be deleted - those objects are now orphaned in the object store"
        return total
    }

    /**
     * @return how many of the given records lost their row but kept their artifacts. The row goes
     * anyway: holding it back would park the failure at the head of the queue and stall every
     * younger record behind it.
     */
    private long deleteArtifacts0(RecordType type, @Nullable Consumer<String> artifacts, List<String> ids) {
        if( !artifacts )
            return 0
        long failed = 0
        for( String id : ids ) {
            try {
                artifacts.accept(id)
            }
            catch (Exception e) {
                failed++
                log.error "Unable to delete the artifacts of ${type} record '${id}' - cause: ${e.message}", e
            }
        }
        return failed
    }

}
