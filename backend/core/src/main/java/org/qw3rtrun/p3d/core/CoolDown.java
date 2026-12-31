package org.qw3rtrun.p3d.core;

import java.util.UUID;

/**
 * What {@link JobFeeder} asks a machine's aggregate to do once a print it was streaming is cancelled
 * or failed (#236): {@link PrinterState#handle(CoolDown)} decides the blocks. Sent through
 * {@code PrinterReactor.handle(CoolDown)} onto the machine's own thread, like {@link HostFeed}.
 */
record CoolDown(UUID jobId) {
}
