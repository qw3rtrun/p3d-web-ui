package org.qw3rtrun.p3d.core;

import java.util.UUID;

/**
 * The farm stream's hand-off for one machine overflowed, so every dashboard missed one of its events
 * (#241). Published by {@code PrinterReactor} on that machine's listener thread and heard by
 * {@link FarmEvents}, which ends every farm subscriber so each reconnects to a fresh snapshot.
 * Deliberately not an {@code EventMessage}: nothing on the bus forwards it and no browser sees it.
 */
record FarmStreamGap(UUID machineId) {
}
