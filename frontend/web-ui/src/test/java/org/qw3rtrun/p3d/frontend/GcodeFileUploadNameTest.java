package org.qw3rtrun.p3d.frontend;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.qw3rtrun.p3d.api.files.FileOutcome;
import org.qw3rtrun.p3d.api.files.GcodeFile;
import org.qw3rtrun.p3d.api.files.GcodeFileService;
import org.qw3rtrun.p3d.api.files.SliceInfo;
import org.reactivestreams.Publisher;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.web.reactive.server.WebTestClient;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.nio.ByteBuffer;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The name a file is stored under is the one the person picked, whatever script it is in (#218).
 *
 * <p>A browser cannot put {@code Ёлка.gcode} in a header at all, so {@code client.ts} sends it
 * percent-encoded with {@code X-File-Name-Encoding: uri}. Without that marker the header is the
 * name as it arrived, so a caller from before #218 - and a slicer script with a literal
 * {@code %} in a name - is stored exactly as before.
 */
class GcodeFileUploadNameTest {

    private final List<String> storedAs = new ArrayList<>();
    private final List<GcodeFile> held = new ArrayList<>();

    private final GcodeFileService files = new GcodeFileService() {
        @Override
        public Publisher<GcodeFile> store(String name, Publisher<ByteBuffer> content) {
            storedAs.add(name);
            var file = new GcodeFile(UUID.randomUUID(), name, null, "a".repeat(64), 4L, 1L,
                    LocalDateTime.of(2026, 12, 30, 12, 0), SliceInfo.unknown(), false);
            held.add(file);
            return Flux.from(content).then(Mono.just(file));
        }

        @Override
        public Optional<GcodeFile> fetch(UUID id) {
            return held.stream().filter(file -> file.id().equals(id)).findFirst();
        }

        @Override
        public Stream<GcodeFile> fetchAll() {
            return Stream.empty();
        }

        @Override
        public Publisher<ByteBuffer> read(UUID id) {
            return Flux.just(ByteBuffer.wrap("G28\n".getBytes()));
        }

        @Override
        public FileOutcome delete(UUID id) {
            return FileOutcome.deleted(id);
        }
    };

    private final WebTestClient client =
            WebTestClient.bindToController(new GcodeFileController(files)).build();

    private WebTestClient.ResponseSpec upload(String header, String encoding) {
        var request = client.post().uri("/api-files").header("X-File-Name", header);
        if (encoding != null) {
            request = request.header("X-File-Name-Encoding", encoding);
        }
        return request.contentType(MediaType.APPLICATION_OCTET_STREAM)
                .bodyValue("G28\n".getBytes())
                .exchange();
    }

    @Test
    void aCyrillicNameSentEncodedIsStoredDecoded() {
        // encodeURIComponent("Ёлка 20mm.gcode"), as the browser sends it.
        upload("%D0%81%D0%BB%D0%BA%D0%B0%2020mm.gcode", "uri")
                .expectStatus().isOk()
                .expectBody().jsonPath("$.name").isEqualTo("Ёлка 20mm.gcode");
        assertThat(storedAs).containsExactly("Ёлка 20mm.gcode");
    }

    @Test
    void aPlusInAnEncodedNameIsAPlusNotASpace() {
        upload("a+b%2Bc.gcode", "uri").expectStatus().isOk();
        assertThat(storedAs).containsExactly("a+b+c.gcode");
    }

    @Test
    void theMarkerIsReadWhateverItsCase() {
        upload("%C3%A9.gcode", " URI ").expectStatus().isOk();
        assertThat(storedAs).containsExactly("é.gcode");
    }

    @Test
    void withoutTheMarkerANameIsStoredAsItArrived() {
        upload("100%25 %41.gcode", null).expectStatus().isOk();
        assertThat(storedAs).containsExactly("100%25 %41.gcode");
    }

    @Test
    void aLatin1NameWithoutTheMarkerStillArrivesWhole() {
        // What a caller from before #218 sends: the header's bytes are ISO-8859-1.
        upload("Würfel groß.gcode", null).expectStatus().isOk();
        assertThat(storedAs).containsExactly("Würfel groß.gcode");
    }

    @Test
    void noNameAtAllIsStillUploadGcode() {
        client.post().uri("/api-files")
                .contentType(MediaType.APPLICATION_OCTET_STREAM)
                .bodyValue("G28\n".getBytes())
                .exchange()
                .expectStatus().isOk();
        assertThat(storedAs).containsExactly("upload.gcode");
    }

    @ParameterizedTest(name = "\"{0}\" is refused")
    @ValueSource(strings = {
            "broken%2.gcode",   // a truncated escape
            "bad%zz.gcode",     // not hex
            "%FF%FE.gcode",     // bytes that are not UTF-8
            "%20%20",           // decodes to nothing anybody would pick
            "a%0D%0AX-Evil:%201.gcode", // CR LF: would split the download's header
            "a%00b.gcode",      // NUL
            "tab%09.gcode",     // any C0 control
            "del%7F.gcode",     // DEL
            "c1%C2%85.gcode",   // a C1 control (NEL), valid UTF-8
            "..%2F..%2Fetc.gcode", // a path separator
            "dir%5Cfile.gcode", // the other one
    })
    void anEncodedNameThatDoesNotDecodeIsABadRequestAndStoresNothing(String header) {
        upload(header, "uri").expectStatus().isBadRequest();
        assertThat(storedAs).isEmpty();
    }

    @Test
    void anEncodingThisServerDoesNotKnowIsABadRequest() {
        upload("Elka.gcode", "base64").expectStatus().isBadRequest();
        assertThat(storedAs).isEmpty();
    }

    // ------------------------------------------------------------------ the name on the way back

    private String dispositionOfADownload(String encodedName) {
        upload(encodedName, "uri").expectStatus().isOk();
        return client.get().uri("/api-files/{id}/content", held.getLast().id())
                .exchange()
                .expectStatus().isOk()
                .returnResult(byte[].class)
                .getResponseHeaders().getFirst(HttpHeaders.CONTENT_DISPOSITION);
    }

    @Test
    void aCyrillicNameDownloadsUnderItsOwnNameAndAnAsciiStandIn() {
        assertThat(dispositionOfADownload("%D0%81%D0%BB%D0%BA%D0%B0%2020mm.gcode")).isEqualTo(
                "attachment; filename=\"____ 20mm.gcode\"; "
                        + "filename*=UTF-8''%D0%81%D0%BB%D0%BA%D0%B0%2020mm.gcode");
    }

    @Test
    void anAsciiNameDownloadsWithTheHeaderItAlwaysHad() {
        // GcodeFileIntegrationTest pins the same spelling end to end.
        assertThat(UploadNames.attachment("saved-as-this.gcode"))
                .isEqualTo("attachment; filename=\"saved-as-this.gcode\"");
    }

    @Test
    void aQuoteIsStillDroppedFromAnAsciiName() {
        assertThat(UploadNames.attachment("say \"hi\".gcode"))
                .isEqualTo("attachment; filename=\"say hi.gcode\"");
    }

    @Test
    void aBackslashLeavesTheQuotedFormAndTravelsInTheEncodedOne() {
        // Only reachable for a name stored before #218 or through another path; decode refuses it.
        assertThat(UploadNames.attachment("a\\b.gcode"))
                .isEqualTo("attachment; filename=\"ab.gcode\"; filename*=UTF-8''a%5Cb.gcode");
    }

    @Test
    void aLatin1NameIsEncodedTooSinceTheQuotedFormIsAsciiOnly() {
        assertThat(UploadNames.attachment("Würfel groß.gcode")).isEqualTo(
                "attachment; filename=\"W_rfel gro_.gcode\"; "
                        + "filename*=UTF-8''W%C3%BCrfel%20gro%C3%9F.gcode");
    }
}
