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
import io.seqera.wave.configuration.ScanConfig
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
 * Artifacts are removed before the row that points at them, so a pass interrupted between the two
 * leaves a row the next pass collects. An artifact delete that fails is logged and the row is
 * removed anyway: its objects then stay in the bucket with nothing left to name them.
 *
 * @author Munish Chouhan <munish.chouhan@seqera.io>
 */
@Slf4j
@Requires(bean = RetentionEnabled)
@Singleton
@CompileStatic
class RetentionService {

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

    @Nullable
    @Inject
    private ScanConfig scanConfig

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

    /**
     * Remove every record, and the artifacts it references, past its organisation's retention
     * period. Safe to repeat: a partially completed pass is resumed by the next run.
     *
     * @return The number of records removed across all types
     */
    long purge() {
        // bound the pass well inside the lease held by the cron, so it cannot still be running
        // when the lease expires and a second replica starts its own pass
        final deadline = Instant.now(clock).plus(config.interval.dividedBy(2))
        long count = 0
        // a type whose artifact service is absent is left alone: dropping the row would strand its
        // objects in the bucket with nothing left to name them
        final types = new ArrayList<RecordType>([RecordType.REQUEST, RecordType.MIRROR])
        if( buildLogService )
            types << RecordType.BUILD
        if( scanService )
            types << RecordType.SCAN
        // shuffled for the same reason as the organisations: a fixed order starves whatever is last
        Collections.shuffle(types)
        for( RecordType type : types )
            count += purgeType(type, deadline, artifactsOf(type), inUseOf(type))
        return count
    }

    /** The service that owns the objects a record of this type points at, or null when it has none */
    protected Consumer<String> artifactsOf(RecordType type) {
        if( type == RecordType.BUILD )
            return { String id -> buildLogService.deleteArtifacts(id) } as Consumer<String>
        if( type == RecordType.SCAN )
            return { String id -> scanService.deleteReports(id) } as Consumer<String>
        return null
    }

    /** Only a scan has state outside the row that a later record can renew under the same id */
    protected Predicate<String> inUseOf(RecordType type) {
        if( type != RecordType.SCAN )
            return null
        return { String id -> scanService.getScanState(id) != null } as Predicate<String>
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
        int failed = 0
        // shuffled: walked in a fixed order, the organisations in front would spend the whole
        // budget every run and the ones behind would never be reached at all
        final orgKeys = new ArrayList<String>(persistenceService.findOrgKeys(type))
        Collections.shuffle(orgKeys)
        for( String orgKey : orgKeys ) {
            if( !Instant.now(clock).isBefore(deadline) ) {
                log.warn "Retention ran out of time on ${type} records - the organisations behind this point go on the next run"
                break
            }
            final period = floorFor(type, policyStore.periodOf(orgKey))
            final before = period != null ? cutoffOf(period) : null
            if( before == null ) {
                skipped++
                continue
            }
            // the organisations are shuffled, so a failure that ends the run would take a random
            // share of the others down with it on every pass
            try {
                count += purge0(type, orgKey, period, before, deadline, artifacts, inUse)
            }
            catch( Exception e ) {
                failed++
                log.error "Retention failed on the ${type} records of '${orgKey}' - the other organisations go on - cause: ${e.message ?: e}", e
            }
        }
        if( skipped && skipped == orgKeys.size() )
            log.warn "Retention removed no ${type} record: all ${skipped} organisation(s) holding them have no period set, or none seen within ${config.policyMaxAge}"
        else if( skipped )
            log.info "Retention skipped ${skipped} organisation(s) holding ${type} records - no period set, or none seen within ${config.policyMaxAge}"
        if( failed )
            log.warn "Retention failed on ${failed} organisation(s) holding ${type} records - they go on the next run"
        return count
    }

    /**
     * A scan record must not outlive the Redis entry that reports its state, or the API answers
     * "succeeded" for a report that has been deleted and suppresses the re-scan that would rebuild
     * it. Other types have nothing outside the row that depends on them.
     *
     * The floor only covers the state left by the scan the row was written for. A re-scan under the
     * same id renews that state without moving the row, so the live check in {@link #purge0} is
     * what actually holds it back; the floor keeps the common case from reaching that check at all.
     */
    protected Duration floorFor(RecordType type, Duration period) {
        if( period == null || type != RecordType.SCAN )
            return period
        final floor = scanConfig?.statusDuration
        return floor != null && floor > period ? floor : period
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
     * Remove every record of one type past its period, a batch at a time until the type is drained
     * or the deadline is reached. Draining within the pass is what keeps retention converging: one
     * batch per run caps removals at a rate a busy type can outrun.
     */
    protected long purge0(RecordType type, String orgKey, Duration period, Instant before, Instant deadline, @Nullable Consumer<String> artifacts, @Nullable Predicate<String> inUse=null) {
        long total = 0
        int kept = 0
        int orphaned = 0
        while( Instant.now(clock) < deadline ) {
            // the query pages oldest first from offset zero, so a record left in place comes back
            // at the head of the next batch: widen the batch by what was kept, or it blocks it
            final int limit = config.batchSize + kept
            final ids = persistenceService.findIdsOlderThan(type, orgKey, before, limit)
            if( !ids )
                break
            final List<String> due = inUse ? ids.findAll { !inUse.test(it) } : ids
            kept = ids.size() - due.size()
            for( String id : due ) {
                // the row goes either way: holding it back would park the failure at the head of
                // the queue and stall every younger record behind it
                try {
                    artifacts?.accept(id)
                }
                catch( Exception e ) {
                    orphaned++
                    log.error "Unable to delete the artifacts of ${type} record '${id}' - the objects are now orphaned in the object store", e
                }
            }
            if( due )
                total += persistenceService.deleteByIds(type, due)
            if( ids.size() < limit )
                break
        }
        if( kept )
            log.debug "Retention kept ${kept} ${type} record(s) of '${orgKey}' still in use - they go on a later pass"
        if( orphaned )
            log.warn "Retention removed ${orphaned} ${type} record(s) of '${orgKey}' whose artifacts could not be deleted - those objects stay in the bucket"
        if( total )
            log.info "Retention removed ${total} ${type} record(s) of '${orgKey}' older than ${period}"
        return total
    }


}
