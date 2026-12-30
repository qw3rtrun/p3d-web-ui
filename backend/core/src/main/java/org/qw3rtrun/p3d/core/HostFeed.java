package org.qw3rtrun.p3d.core;

import java.util.UUID;

/**
 * What {@link JobFeeder} tells a machine's aggregate about a job this host is streaming to it
 * (#227), so {@link PrinterState#busyWith()} can answer "a job is printing on it". Sent through
 * {@code PrinterReactor.hostFeed} onto the machine's own thread, never set as a shared flag; the
 * feeder sends {@link Begin} once a feed is recorded and {@link End} from every path that removes
 * one. An {@link End} naming a job that is not the one feeding clears nothing, so a late one is
 * harmless.
 */
sealed interface HostFeed {

    UUID jobId();

    record Begin(UUID jobId, String fileName) implements HostFeed {
    }

    record End(UUID jobId) implements HostFeed {
    }
}
