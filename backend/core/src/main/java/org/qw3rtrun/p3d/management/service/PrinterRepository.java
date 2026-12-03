package org.qw3rtrun.p3d.management.service;

import org.qw3rtrun.p3d.management.model.PrinterEntity;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Optional;
import java.util.UUID;

public interface PrinterRepository extends JpaRepository<PrinterEntity, UUID> {

    /**
     * The machine a slicer's {@code X-Api-Key} addresses - issue #181.
     *
     * <p>An {@code Optional} and not a list, which the unique constraint on {@code api_key} is what
     * makes honest. Called once per request on {@code /octoprint/**}, so it is the one query in this
     * module on an authentication path: nothing caches the answer, deliberately, so a regenerated
     * key stops working on the next request rather than whenever a cache happened to expire.
     *
     * <p>Callers must refuse a null or blank key before asking - a row with no key must never
     * authenticate, and a {@code WHERE api_key IS NULL} is not what this question means.
     */
    Optional<PrinterEntity> findByApiKey(String apiKey);
}
