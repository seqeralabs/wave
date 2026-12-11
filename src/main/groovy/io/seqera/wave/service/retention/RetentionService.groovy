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

import groovy.transform.CompileStatic
import groovy.util.logging.Slf4j
import io.micronaut.context.annotation.Requires
import io.seqera.wave.configuration.ContainerRequestConfig
import io.seqera.wave.configuration.RetentionConfig
import io.seqera.wave.configuration.RetentionEnabled
import io.seqera.wave.service.persistence.PersistenceService
import jakarta.inject.Inject
import jakarta.inject.Singleton
/**
 * Implements the retention of the Wave container request records.
 *
 * A request row points at no stored object, so removing it orphans nothing, and the endpoints that
 * read one already answer 404 when it is gone. Builds, scans and mirrors are content-addressed and
 * shared between organisations, so they are kept whatever their age.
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

    @Inject
    private RetentionPolicyStore policyStore

    @Inject
    private ContainerRequestConfig requestConfig

    // replaced by the tests so the pass budget does not depend on wall time
    private Clock clock = Clock.systemUTC()

    /**
     * Remove every container request past its organisation's retention period. Safe to repeat: a
     * partially completed pass is resumed by the next run.
     *
     * Only organisations that actually hold requests are considered, and one with no usable period
     * is skipped rather than deleted under a guess: a period Wave has not been told recently may
     * since have been raised, and a deletion cannot be undone.
     *
     * @return The number of records removed
     */
    long purge() {
        // bound the pass well inside the lease held by the cron, so it cannot still be running
        // when the lease expires and a second replica starts its own pass
        final deadline = Instant.now(clock).plus(config.interval.dividedBy(2))
        long count = 0
        int skipped = 0
        int failed = 0
        // shuffled: walked in a fixed order, the organisations in front would spend the whole
        // budget every run and the ones behind would never be reached at all
        final orgKeys = new ArrayList<String>(persistenceService.findRequestOrgKeys())
        Collections.shuffle(orgKeys)
        for( String orgKey : orgKeys ) {
            if( !Instant.now(clock).isBefore(deadline) ) {
                log.warn "Retention ran out of time - the organisations behind this point go on the next run"
                break
            }
            final period = floorFor(policyStore.periodOf(orgKey))
            final before = period != null ? cutoffOf(period) : null
            if( before == null ) {
                skipped++
                continue
            }
            // the organisations are shuffled, so a failure that ends the run would take a random
            // share of the others down with it on every pass
            try {
                count += purge0(orgKey, period, before, deadline)
            }
            catch( Exception e ) {
                failed++
                log.error "Retention failed on the records of '${orgKey}' - the other organisations go on - cause: ${e.message ?: e}", e
            }
        }
        if( skipped && skipped == orgKeys.size() )
            log.warn "Retention removed no record: all ${skipped} organisation(s) holding them have no period set, or none seen within ${config.policyMaxAge}"
        else if( skipped )
            log.info "Retention skipped ${skipped} organisation(s) - no period set, or none seen within ${config.policyMaxAge}"
        if( failed )
            log.warn "Retention failed on ${failed} organisation(s) - they go on the next run"
        return count
    }

    /**
     * A request row must not be removed while a token still resolves through it: the describe and
     * view endpoints would answer 404 for a run still going, and its expiry extension would do
     * nothing. {@code wave.tokens.cache.max-duration} is measured from the row's creation, so a row
     * older than it can have no live token - and Platform's minimum period is shorter than the
     * default ceiling, so a short period would otherwise reach rows still in use.
     */
    protected Duration floorFor(Duration period) {
        if( period == null )
            return null
        final floor = requestConfig?.cacheMaxDuration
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
     * Remove every request of one organisation past its period, a batch at a time until it is
     * drained or the deadline is reached. Draining within the pass is what keeps retention
     * converging: one batch per run caps removals at a rate a busy organisation can outrun.
     */
    protected long purge0(String orgKey, Duration period, Instant before, Instant deadline) {
        long total = 0
        while( Instant.now(clock) < deadline ) {
            // the query pages oldest first from offset zero, so each batch is the next oldest
            final ids = persistenceService.findRequestIdsOlderThan(orgKey, before, config.batchSize)
            if( !ids )
                break
            total += persistenceService.deleteRequestsByIds(ids)
            if( ids.size() < config.batchSize )
                break
        }
        if( total )
            log.info "Retention removed ${total} record(s) of '${orgKey}' older than ${period}"
        return total
    }

}
