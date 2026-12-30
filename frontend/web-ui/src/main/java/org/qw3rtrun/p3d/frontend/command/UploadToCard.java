package org.qw3rtrun.p3d.frontend.command;

import java.util.UUID;

/**
 * Write a file the server already holds onto a machine's SD card.
 *
 * <p>Not a {@link PrinterCommand} - the only request on this surface that is not, since a transfer
 * is tens of thousands of blocks over several minutes and goes to
 * {@code PrinterControl.uploadToCard} rather than through {@code send}.
 *
 * <p>It carries no bytes: the browser uploads to {@code /api-files} first, which streams the file
 * into a content-addressed store, and this names the result - so the same file can reach several
 * machines without being sent again, and a failed transfer can be retried without a re-upload.
 *
 * <p>It names no card name either: the file goes onto the card under the short name it was given
 * when it landed (issue #214), which comes back on the event stream with the first progress report.
 * A client that still sends the {@code name} this record used to carry is not refused - the field is
 * ignored, like any other the record does not declare (issue #216).
 *
 * @param fileId the file in the server's store
 * @param binary whether to ask for Marlin's Binary Protocol ({@code M28 B1} and packets) rather
 *               than the ASCII {@code M28}/write-loop/{@code M29}. Omitted binds {@code false},
 *               which is the right server default: the capable path is opt-in over the wire even
 *               though the page's checkbox is ticked by default, so a client written against the
 *               older contract keeps the behaviour it was written for. A machine that never
 *               reported {@code Cap:BINARY_FILE_TRANSFER} is refused with 409 rather than quietly
 *               downgraded. <strong>{@code Boolean} and not {@code boolean}</strong>, normalised
 *               below - see the class note
 * @param trim   whether to drop comments and blank lines rather than put the stored bytes on the
 *               card - issue #146's "Trim GCode". Only a <em>binary</em> transfer has anything to
 *               decide: the ASCII write loop strips on every transfer and always has, so this asks
 *               the byte-exact path to behave the same way. Omitted binds {@code false}, which keeps
 *               a binary transfer byte-exact for a client written against the older contract, and
 *               nothing refuses it - there is no capability behind it. What actually ran comes back
 *               as {@code SdUploadProgressed.trimmed}. {@code Boolean} for the same reason
 *               {@code binary} is
 * @param preheat whether to start heating the machine to the file's own first-layer temperatures
 *               while the transfer runs - issue #186, minutes of heating taken off the front of the
 *               print. It carries no temperature and cannot: <strong>the server resolves them from
 *               the stored file</strong> and does nothing at all if the file named none, which is
 *               silent rather than an error - the file's own start G-code heats the printer when the
 *               print begins, so this is an optimisation. Omitted binds {@code false}, so an
 *               existing client never warms a printer up by accident. What actually happened comes
 *               back as {@code SdUploadProgressed.preheat}, which is null when nothing was heated.
 *               {@code Boolean} for the same reason {@code binary} is
 */
public record UploadToCard(UUID fileId, Boolean binary, Boolean trim, Boolean preheat) {

    // binary, trim and preheat are boxed because a primitive one cannot be omitted from the body: Jackson 3's
    // FAIL_ON_NULL_FOR_PRIMITIVES is on by default, so `boolean` answers every body without the
    // field with "Cannot map `null` into type `boolean`" - a 400 on the request every existing
    // client sends, measured rather than reasoned about. Normalising here rather than at the two
    // call sites keeps the accessors non-null, so unboxing them is safe; the same reason HomeAxes
    // and MoveAxes carry Boolean.
    public UploadToCard {
        if (fileId == null) {
            throw new IllegalArgumentException("a file is required");
        }
        binary = binary != null && binary;
        trim = trim != null && trim;
        preheat = preheat != null && preheat;
    }
}
