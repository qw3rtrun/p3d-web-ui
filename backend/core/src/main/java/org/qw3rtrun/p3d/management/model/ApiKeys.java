package org.qw3rtrun.p3d.management.model;

import java.security.SecureRandom;
import java.util.Base64;

/**
 * Mints the bearer credential a slicer addresses one machine with - issue #181.
 *
 * <p><strong>Not a {@code UUID}.</strong> A key here is a secret, and a {@code UUID} is an
 * identifier wearing a secret's clothes: six of its bits are the fixed version and variant nibbles,
 * it is routinely printed in logs and URLs because every other id in this farm is one, and the
 * random-version generator is the only one of the seven that is entirely unpredictable. 32 bytes
 * from {@link SecureRandom} is 256 bits with no structure at all, and it is cheap - a slicer sends
 * it once per upload, not once per frame.
 *
 * <p>URL-safe Base64 without padding, which makes it 43 characters of {@code [A-Za-z0-9_-]}: it
 * goes in an {@code X-Api-Key} header and into a text box in PrusaSlicer, so it must survive being
 * pasted, quoted in a shell and put in a query string by somebody who should not have, with no
 * {@code +}, {@code /} or {@code =} to be escaped on the way.
 *
 * <p>Internal to {@code management} - the key is persisted here, read back by
 * {@code MachineManagementService}, and never regenerated anywhere else. The Liquibase backfill in
 * {@code BackfillApiKeys} calls this rather than inventing a second generator in SQL, so a row
 * written by the migration is indistinguishable from one written by a registration.
 */
public final class ApiKeys {

    /** 256 bits. Nothing in this farm needs guessing to be merely hard rather than hopeless. */
    private static final int BYTES = 32;

    private static final SecureRandom RANDOM = new SecureRandom();

    private ApiKeys() {
    }

    public static String generate() {
        var bytes = new byte[BYTES];
        RANDOM.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }
}
