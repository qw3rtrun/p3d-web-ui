package org.qw3rtrun.p3d.core;

import org.qw3rtrun.p3d.api.files.Preheat;

/**
 * The preheat a card transfer leads with (#186, #236): {@link PrinterState#handle(CardPreheat,
 * org.qw3rtrun.p3d.terminal.GSender)} decides the blocks and {@link SdUploader} carries them inside
 * the transfer's own exclusive source - see that class's javadoc for why only that orders them.
 */
record CardPreheat(Preheat preheat) {
}
