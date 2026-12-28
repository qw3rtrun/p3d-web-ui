package org.qw3rtrun.p3d.files;

import org.junit.jupiter.api.Test;
import org.qw3rtrun.p3d.api.files.GcodeFile;
import org.qw3rtrun.p3d.api.files.GcodeFileService;
import org.qw3rtrun.p3d.api.files.SliceInfo;
import org.qw3rtrun.p3d.files.model.GcodeFileEntity;
import org.qw3rtrun.p3d.files.service.GcodeBlobStore;
import org.qw3rtrun.p3d.files.service.GcodeFileRepository;
import org.qw3rtrun.p3d.files.service.GcodeFileServiceImpl;
import org.qw3rtrun.p3d.files.service.GcodeThumbnailRepository;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.LocalDateTime;
import java.util.Base64;
import java.util.UUID;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The store and the row, agreeing - against the real Liquibase schema, since an entity and a
 * changeset disagreeing is a production-only failure that has already happened once over a reserved
 * word. Boots this module alone, against {@code db/changelog/gcode-files.xml} rather than the
 * application-wide changelog {@code :app} assembles.
 */
@SpringBootTest
class GcodeFileServiceTest {

    // every test uses distinct content on purpose: tests share one context and database, and the
    // store deduplicates by content, so identical bytes would find each other's rows.

    @SpringBootApplication
    static class TestApp {
    }

    // not @TempDir: the store is a Spring bean built when the context starts, so the directory must
    // exist before JUnit would hand one over.
    @DynamicPropertySource
    static void blobRoot(DynamicPropertyRegistry registry) throws IOException {
        var root = Files.createTempDirectory("gcode-blobs-");
        root.toFile().deleteOnExit();
        registry.add("p3d.files.root", root::toString);
    }

    @Autowired
    private GcodeFileService files;

    @Autowired
    private GcodeFileRepository repo;

    private static ByteBuffer chunk(String text) {
        return ByteBuffer.wrap(text.getBytes(StandardCharsets.UTF_8));
    }

    private GcodeFile store(String name, String content) {
        return Mono.from(files.store(name, Flux.just(chunk(content)))).block();
    }

    private static String contentOf(String marker) {
        return """
                ;FLAVOR:Marlin
                ;TIME:3661
                ;Filament used: 1.2345m
                ;Layer height: 0.2
                ;Generated with Cura_SteamEngine 5.2.1
                G28
                G1 X%s
                """.formatted(marker);
    }

    @Test
    void anUploadIsRecordedWithWhatWasCountedAndWhatTheSlicerSaid() {
        var stored = store("benchy.gcode", contentOf("10"));

        assertNotNull(stored.id());
        assertEquals("benchy.gcode", stored.name());
        assertEquals(64, stored.contentHash().length(), "SHA-256 as lower-case hex");
        assertEquals(contentOf("10").length(), stored.sizeBytes());
        assertEquals(7, stored.lineCount());
        assertEquals("Cura_SteamEngine 5.2.1", stored.slice().slicer());
        assertEquals(3661L, stored.slice().estimatedSeconds());
        assertEquals(0, new BigDecimal("0.2").compareTo(stored.slice().layerHeight()));
    }

    // deliberate: a job holds a file id, and two ids on identical bytes would mean recovery had to
    // guess which copy a print was reading.
    @Test
    void theSameBytesUploadedTwiceAreOneFile() {
        var first = store("benchy.gcode", contentOf("11"));
        var second = store("benchy-final.gcode", contentOf("11"));

        assertEquals(first.id(), second.id());
        assertEquals("benchy.gcode", second.name(), "the name it was first stored under");
        assertEquals(1, files.fetchAll().filter(f -> f.id().equals(first.id())).count());
    }

    @Test
    void differentBytesAreDifferentFiles() {
        var first = store("a.gcode", contentOf("12"));
        var second = store("b.gcode", contentOf("13"));

        assertFalse(first.id().equals(second.id()));
        assertFalse(first.contentHash().equals(second.contentHash()));
    }

    @Test
    void whatWasUploadedIsWhatIsReadBack() {
        var content = contentOf("30");
        var stored = store("readback.gcode", content);

        var read = Flux.from(files.read(stored.id()))
                .map(buffer -> StandardCharsets.UTF_8.decode(buffer).toString())
                .reduce("", String::concat)
                .block();

        assertEquals(content, read);
    }

    @Test
    void anUnknownIdReadsAsEmptyRatherThanFailing() {
        assertTrue(files.fetch(UUID.randomUUID()).isEmpty());
        assertEquals(0, Flux.from(files.read(UUID.randomUUID())).count().block());
    }

    @Test
    void aStoredFileCanBeFetchedById() {
        var stored = store("fetchable.gcode", contentOf("40"));

        var fetched = files.fetch(stored.id()).orElse(null);

        assertNotNull(fetched);
        assertEquals(stored.contentHash(), fetched.contentHash());
    }

    /** Deleting forgets the row and the bytes, since nothing else refers to them. */
    @Test
    void deletingRemovesTheRowAndTheContent() {
        var stored = store("doomed.gcode", contentOf("50"));

        files.delete(stored.id());

        assertTrue(files.fetch(stored.id()).isEmpty());
        assertEquals(0, Flux.from(files.read(stored.id())).count().block(),
                "and the bytes went with it");
    }

    /** A file nothing could be read from is still stored, because it is still printable. */
    @Test
    void aFileWithNoSlicerHeaderIsStoredAnyway() {
        var stored = store("handwritten.gcode", "G28\nG1 X10\n");

        assertEquals(2, stored.lineCount());
        assertFalse(stored.slice().isKnown());
    }

    @Test
    void theListingIsNewestFirst() {
        var first = store("first.gcode", contentOf("60"));
        var second = store("second.gcode", contentOf("70"));

        try (Stream<GcodeFile> all = files.fetchAll()) {
            var ids = all.map(GcodeFile::id).toList();
            assertTrue(ids.indexOf(second.id()) <= ids.indexOf(first.id()),
                    "the most recently uploaded file comes first");
        }
    }

    // ------------------------------------------------- the short name, chosen at landing - issue #214

    // the upload's own answer carries it, so a page can show it before anything is on a card.
    @Test
    void aFileGetsItsShortNameWhenItLands() {
        var stored = store("short-name-at-landing.gcode", contentOf("90"));

        assertEquals("SHOR~", stored.shortName().substring(0, 5), "a generated 8.3 name: " + stored.shortName());
        assertTrue(stored.shortName().endsWith(".GCO"), stored.shortName());
        assertEquals(stored.shortName(), files.shortName(stored.id()).orElseThrow());
    }

    // the column is loaded on every fetch anyway, so what is under test is that describe() hands it
    // out - a page matching a stored file against an M20 listing has only this to match on.
    @Test
    void theShortNameReachesEveryWayTheRowIsRead() {
        var stored = store("a_very_long_benchy_name.gcode", contentOf("91"));

        assertEquals(stored.shortName(), files.fetch(stored.id()).orElseThrow().shortName());
        try (Stream<GcodeFile> all = files.fetchAll()) {
            assertEquals(stored.shortName(), all.filter(f -> f.id().equals(stored.id()))
                    .findFirst().orElseThrow().shortName(), "and in the listing, not only by id");
        }
    }

    // two uploads of one name with different bytes are two files, and both must fit on one card:
    // the same short name would make the second transfer overwrite the first.
    @Test
    void twoFilesWithTheSameNameGetDifferentShortNames() {
        var first = store("twin.gcode", contentOf("92"));
        var second = store("twin.gcode", contentOf("93"));

        assertNotEquals(first.id(), second.id());
        assertEquals("TWIN.GCO", first.shortName(), "the first keeps its own spelling");
        assertNotEquals(first.shortName(), second.shortName());
        assertTrue(second.shortName().startsWith("TWIN~"), second.shortName());
    }

    // a re-upload of the same bytes is the same file, and the name on a card must not move.
    @Test
    void aReUploadKeepsTheShortName() {
        var first = store("kept-name.gcode", contentOf("94"));
        var again = store("renamed-on-upload.gcode", contentOf("94"));

        assertEquals(first.shortName(), again.shortName());
    }

    // a row stored before #214 has none; the startup backfill names it, and shortName() does on the
    // spot when an upload to a card gets there first.
    @Test
    void aRowStoredBeforeShortNamesWereChosenAtLandingIsNamedByTheBackfill() {
        var old = repo.save(new GcodeFileEntity(UUID.randomUUID(), "from-before-214.gcode", null,
                "b".repeat(64), 10, 1, LocalDateTime.now(), SliceInfo.unknown()));
        var asked = repo.save(new GcodeFileEntity(UUID.randomUUID(), "asked-first.gcode", null,
                "c".repeat(64), 10, 1, LocalDateTime.now(), SliceInfo.unknown()));
        assertNull(files.fetch(old.getId()).orElseThrow().shortName(), "the state before the backfill");

        var onTheSpot = files.shortName(asked.getId()).orElseThrow();
        ((GcodeFileServiceImpl) files).backfillShortNames();

        assertTrue(files.fetch(old.getId()).orElseThrow().shortName().startsWith("FROM~"));
        assertEquals(onTheSpot, files.fetch(asked.getId()).orElseThrow().shortName(),
                "the name given on the spot is the one kept");
    }

    private static byte[] png(int width, int height) throws IOException {
        var out = new ByteArrayOutputStream();
        ImageIO.write(new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB), "png", out);
        return out.toByteArray();
    }

    /** {@link #contentOf} with a PrusaSlicer thumbnail block in front of it. */
    private static String withThumbnail(byte[] png, int width, int height, String marker) {
        var encoded = Base64.getEncoder().encodeToString(png);
        var sb = new StringBuilder("; generated by PrusaSlicer 2.9.6\n;\n");
        sb.append("; thumbnail begin ").append(width).append('x').append(height).append(' ')
                .append(encoded.length()).append('\n');
        for (int i = 0; i < encoded.length(); i += 78) {
            sb.append("; ").append(encoded, i, Math.min(encoded.length(), i + 78)).append('\n');
        }
        return sb.append("; thumbnail end\n;\n").append(contentOf(marker)).toString();
    }

    @Test
    void theSlicersPictureIsKeptAndEveryWayTheRowIsReadSaysSo() throws IOException {
        var png = png(30, 20);
        var stored = store("pictured.gcode", withThumbnail(png, 30, 20, "100"));

        assertTrue(stored.thumbnail(), "the upload's own answer");
        assertTrue(files.fetch(stored.id()).orElseThrow().thumbnail(), "by id");
        try (Stream<GcodeFile> all = files.fetchAll()) {
            assertTrue(all.filter(f -> f.id().equals(stored.id())).findFirst().orElseThrow()
                    .thumbnail(), "and in the listing");
        }
        var thumbnail = files.thumbnail(stored.id()).orElseThrow();
        assertEquals("image/png", thumbnail.mediaType());
        assertEquals(30, thumbnail.width());
        assertEquals(20, thumbnail.height());
        assertArrayEquals(png, thumbnail.data(), "byte for byte what the slicer encoded");
    }

    @Test
    void aFileWithNoPictureHasNone() {
        var stored = store("unpictured.gcode", contentOf("101"));

        assertFalse(stored.thumbnail());
        assertFalse(files.fetch(stored.id()).orElseThrow().thumbnail());
        assertTrue(files.thumbnail(stored.id()).isEmpty());
    }

    // the thumbnail row refers to the file's, so this is also the foreign key not refusing the delete.
    @Test
    void deletingAFileTakesItsPictureWithIt() throws IOException {
        var stored = store("pictured-doomed.gcode", withThumbnail(png(8, 8), 8, 8, "102"));

        files.delete(stored.id());

        assertTrue(files.fetch(stored.id()).isEmpty());
        assertTrue(files.thumbnail(stored.id()).isEmpty());
    }

    // a file stored before thumbnails were kept has no row at all; uploading the same bytes again is
    // one of the two ways it gets one (the other being the backfill after start up).
    @Test
    void aFileNeverReadForAPictureIsReadWhenItIsUploadedAgain(
            @Autowired GcodeThumbnailRepository thumbnails) throws IOException {
        var content = withThumbnail(png(12, 12), 12, 12, "103");
        var stored = store("older.gcode", content);
        thumbnails.deleteById(stored.id());
        assertFalse(files.fetch(stored.id()).orElseThrow().thumbnail(), "as if stored long ago");

        var again = store("older-again.gcode", content);

        assertEquals(stored.id(), again.id());
        assertTrue(again.thumbnail());
        assertEquals(12, files.thumbnail(stored.id()).orElseThrow().width());
    }

    /** {@link #contentOf} with the trailing settings fence a real PrusaSlicer file ends with. */
    private static String withFence(String marker, String hotend, String bed) {
        return contentOf(marker) + """
                ; prusaslicer_config = begin
                ; filament_type = PET
                ; first_layer_bed_temperature = %s
                ; first_layer_temperature = %s
                ; idle_temperature = nil
                ; prusaslicer_config = end
                """.formatted(bed, hotend);
    }

    // The fence is rows in a table of its own, read once when the file was stored - against the real
    // Liquibase schema, which is what this class is for: a composite key and a 4000-character value
    // column are exactly the kind of thing an entity and a changeset disagree about.
    @Test
    void theSlicersSettingsAreKeptAsRowsAndReadBackByKey() {
        var stored = store("fenced.gcode", withFence("110", "240", "75"));

        var metadata = files.metadata(stored.id());

        assertEquals("240", metadata.get("first_layer_temperature").orElseThrow());
        assertEquals("PET", metadata.get("filament_type").orElseThrow());
        assertEquals("nil", metadata.get("idle_temperature").orElseThrow(), "kept as written");
        assertTrue(metadata.values().size() >= 4, "the summary lines count too: " + metadata.values());
    }

    // Two numbers on the record itself, so a listing of a hundred files costs one extra query -
    // and the whole fence stays off it.
    @Test
    void aFenceThatNamesTheFirstLayerOffersAPreheatEveryWayTheRowIsRead() {
        var stored = store("preheatable.gcode", withFence("111", "215", "60"));

        assertEquals(0, new BigDecimal("215").compareTo(stored.preheat().hotend()));
        assertEquals(0, new BigDecimal("60").compareTo(stored.preheat().bed()));
        assertEquals(0, new BigDecimal("215").compareTo(
                files.fetch(stored.id()).orElseThrow().preheat().hotend()), "by id");
        try (Stream<GcodeFile> all = files.fetchAll()) {
            assertEquals(0, new BigDecimal("60").compareTo(all
                    .filter(f -> f.id().equals(stored.id())).findFirst().orElseThrow()
                    .preheat().bed()), "and in the listing");
        }
    }

    // A Cura file names no first-layer temperature, and that is a fact rather than a failure: null,
    // never a zeroed record, so a page can tell "nobody said" from "zero degrees".
    @Test
    void aFileWithNoFenceOffersNoPreheatAndStillReadsAsRead() {
        var stored = store("unfenced.gcode", contentOf("112"));

        assertNull(stored.preheat());
        assertNull(files.fetch(stored.id()).orElseThrow().preheat());
        assertFalse(files.metadata(stored.id()).isEmpty(),
                "Cura's own ;TIME: and ;Layer height: lines are keys like any other");
    }

    @Test
    void theMetadataOfAFileTheFarmDoesNotHoldIsEmptyRatherThanFailing() {
        assertTrue(files.metadata(UUID.randomUUID()).isEmpty());
    }

    // the metadata rows refer to the file's, so this is also the foreign key not refusing the delete.
    @Test
    void deletingAFileTakesItsSettingsWithIt() {
        var stored = store("fenced-doomed.gcode", withFence("113", "240", "75"));
        assertFalse(files.metadata(stored.id()).isEmpty());

        files.delete(stored.id());

        assertTrue(files.metadata(stored.id()).isEmpty());
    }

    // a row pointing at content the store does not hold would be a file that lists fine and fails
    // when a print starts.
    @Test
    void theRowAndTheBlobAgree(@Autowired GcodeBlobStore blobs) {
        var stored = store("addressed.gcode", contentOf("80"));

        assertTrue(blobs.holds(stored.contentHash()));
    }
}
