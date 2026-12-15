package org.qw3rtrun.p3d.terminal;

import org.qw3rtrun.p3d.g.code.core.command.GBlockDraft;
import org.qw3rtrun.p3d.g.code.core.command.GCommand;
import org.qw3rtrun.p3d.g.code.core.command.GCommentPart;
import org.qw3rtrun.p3d.g.code.core.command.GFlagWord;
import org.qw3rtrun.p3d.g.code.core.command.GParameterWord;
import org.qw3rtrun.p3d.g.code.core.command.GUnnamedStr;
import org.qw3rtrun.p3d.g.code.core.command.GWord;
import org.qw3rtrun.p3d.g.code.core.strict.GStrictWriter;
import org.qw3rtrun.p3d.g.code.core.strict.GStringEscape;
import org.qw3rtrun.p3d.g.code.core.token.GFloat;
import org.qw3rtrun.p3d.g.code.core.token.GInt;
import org.qw3rtrun.p3d.g.code.core.token.GLetter;
import org.qw3rtrun.p3d.g.code.core.token.GNumber;
import org.qw3rtrun.p3d.g.code.core.token.GQuotedString;
import org.qw3rtrun.p3d.g.code.core.token.GTailComment;
import org.qw3rtrun.p3d.g.code.core.block.XorCheckSum;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * Issue #203: sends what {@link GStrictWriter} writes - spaced and with {@code noWhitespace} - to a
 * running Marlin, in practice the simulator, and prints what each line answered. Spec 11 claims every
 * strict block is one stock Marlin reads with {@code GCODE_QUOTED_STRINGS}; this measures that claim
 * on the firmware at hand: adjacent words, quoted strings (one holding a {@code ;}), {@code T} as a
 * parameter, {@code G53} chaining, and a tail comment after the checksum.
 *
 * <p>A hand-run probe and not a test: it needs a listener on the far end. It homes and moves the
 * machine, sets the hotend target to 50 and back to 0, and asks the card for a file that is not there.
 *
 * <p>The {@code strings} battery sends every command Marlin reads a string argument for, quoted, and
 * shows whether the firmware took the quotes off: it writes, selects, prints and deletes
 * {@code strict.gco} and {@code slog.gco} on the card, starts and stops the print timer, and ends
 * with {@code M16}, which kills the machine if the name it is given is not the firmware's own.
 *
 * <p>Usage: {@code StrictGCodeProbe [host] [port] [all|basic|strings]}, defaulting to
 * {@code localhost 8099 all}.
 */
public final class StrictGCodeProbe {

    private static final GStrictWriter SPACED = new GStrictWriter(false, true);
    private static final GStrictWriter COMPACT = new GStrictWriter(true, true); // the space after N<n>: qw3rtrun/Marlin#2
    private static final GStrictWriter MARLIN = new GStrictWriter(false, true, GStringEscape.MARLIN_ESCAPE);

    private StrictGCodeProbe() {
    }

    /** One send: its label, its bytes, and how many lines - so how many `ok`s - they hold. */
    private record Probe(String label, String wire) {
        int lines() {
            return wire.split("\n").length;
        }
    }

    public static void main(String[] args) throws Exception {
        var host = args.length > 0 ? args[0] : "localhost";
        var port = args.length > 1 ? Integer.parseInt(args[1]) : 8099;
        var which = args.length > 2 && !args[2].isBlank() ? args[2] : "all";
        var probes = new ArrayList<Probe>();
        if (!which.equals("strings")) probes.addAll(battery());
        if (!which.equals("basic")) probes.addAll(stringArgs());

        try (var socket = new Socket(host, port)) {
            var in = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
            var out = socket.getOutputStream();

            socket.setSoTimeout(1500);
            System.out.println("=== banner ===");
            for (var line : drain(in)) System.out.println("  << " + line);
            socket.setSoTimeout(12000);

            for (var probe : probes) {
                System.out.println();
                System.out.println("=== " + probe.label() + " ===");
                for (var line : probe.wire().split("\n")) System.out.println("  >> " + line);
                var wire = probe.wire().endsWith("\n") ? probe.wire() : probe.wire() + "\n";
                out.write(wire.getBytes(StandardCharsets.UTF_8));
                out.flush();
                for (int i = 0; i < probe.lines(); i++) {
                    var replies = drain(in);
                    if (replies.isEmpty()) System.out.println("  !! no reply within the read window");
                    for (var line : replies) System.out.println("  << " + line);
                }
            }
        }
    }

    /** Everything up to and including the `ok` that ends one answer; see {@code GCodeLiveProbe.drain}. */
    private static List<String> drain(BufferedReader in) {
        var lines = new ArrayList<String>();
        try {
            String line;
            while ((line = in.readLine()) != null) {
                lines.add(line);
                var trimmed = line.trim();
                if (trimmed.length() >= 2 && trimmed.regionMatches(true, 0, "ok", 0, 2)) break;
                if (lines.size() > 400) break;
            }
        } catch (Exception quiet) {
            // a read timeout
        }
        return lines;
    }

    private static GCommand cmd(char letter, int number, GWord... params) {
        return new GCommand(new GLetter(letter),new GInt(number, Integer.toString(number)), List.of(params));
    }

    private static GWord p(char letter, String value) {
        GNumber number = value.contains(".") ? new GFloat(value) : new GInt(Integer.parseInt(value), value);
        var id = new GLetter(letter);
        return new GParameterWord<>(id, number, List.of(id, number));
    }

    private static GWord flag(char letter) {
        var id = new GLetter(letter);
        return new GFlagWord(id, List.of(id));
    }

    private static GWord str(String text) {
        var s = new GQuotedString(text);
        return new GUnnamedStr(s, List.of(s));
    }

    /** M110 N0, unframed, so each framed probe starts its own numbering at 1. */
    private static Probe reset() {
        return new Probe("M110 N0 - reset the line counter", "M110 N0");
    }

    private static List<Probe> battery() {
        var p = new ArrayList<Probe>();
        var m114 = cmd('M', 114);
        var m105 = cmd('M', 105);

        p.add(new Probe("G28 home (spaced)", SPACED.encode(cmd('G', 28))));

        // Adjacent words: Marlin's parser must find X, Y, F with no space between them.
        p.add(new Probe("G1 spaced", SPACED.encode(cmd('G', 1, p('X', "12.5"), p('Y', "7.25"), p('F', "3000")))));
        p.add(new Probe("M114 - expect X12.50 Y7.25", SPACED.encode(m114)));
        p.add(new Probe("G1 compact", COMPACT.encode(cmd('G', 1, p('X', "33.5"), p('Y', "21.75"), p('F', "3000")))));
        p.add(new Probe("M114 - expect X33.50 Y21.75", SPACED.encode(m114)));
        p.add(new Probe("G28 X Y flags compact", COMPACT.encode(cmd('G', 28, flag('X'), flag('Y')))));
        p.add(new Probe("M114 - expect X/Y at home", SPACED.encode(m114)));

        // T as a parameter, not a tool change.
        p.add(new Probe("M104 T0 S50 compact", COMPACT.encode(cmd('M', 104, p('T', "0"), p('S', "50")))));
        p.add(new Probe("M105 - expect target /50", SPACED.encode(m105)));
        p.add(new Probe("M104 T0 S0 spaced", SPACED.encode(cmd('M', 104, p('T', "0"), p('S', "0")))));
        p.add(new Probe("M105 - expect target /0", SPACED.encode(m105)));
        p.add(new Probe("T0 tool change", SPACED.encode(cmd('T', 0))));

        // Quoted strings. M118 echoes its argument, so the echo shows whether the quotes were taken off.
        p.add(new Probe("M118 quoted, spaced", SPACED.encode(cmd('M', 118, str("probe speaking")))));
        p.add(new Probe("M118 quoted, compact", COMPACT.encode(cmd('M', 118, str("probe speaking")))));
        p.add(new Probe("M118 E1 then a string, compact", COMPACT.encode(cmd('M', 118, p('E', "1"), str("to echo")))));
        p.add(new Probe("M118 a string holding ';'", SPACED.encode(cmd('M', 118, str("a;b")))));
        p.add(new Probe("M118 an empty string", SPACED.encode(cmd('M', 118, str("")))));
        p.add(new Probe("M117 quoted, compact", COMPACT.encode(cmd('M', 117, str("Hello strict")))));
        p.add(new Probe("M23 quoted, spaced - name in the failure", SPACED.encode(cmd('M', 23, str("nofile.gco")))));
        p.add(new Probe("M23 quoted, compact - name in the failure", COMPACT.encode(cmd('M', 23, str("nofile.gco")))));
        // Marlin's escape mode (strict spec 4.4): expect the echo say "hi" \ ok, framed too.
        p.add(new Probe("M118 Marlin-escaped quote and backslash", MARLIN.encode(cmd('M', 118, str("say \"hi\" \\ ok")))));
        p.add(new Probe("N1 M118 Marlin-escaped, framed", MARLIN.frame(1, cmd('M', 118, str("q\"\\")), new XorCheckSum())));

        // Every later field a parameter; and the one chain.
        p.add(new Probe("G28 G0 X0 - G0 as a parameter", SPACED.encode(cmd('G', 28, p('G', "0"), p('X', "0")))));
        p.add(new Probe("G53 alone", SPACED.encode(cmd('G', 53))));
        p.add(new Probe("G54 back to the workspace", SPACED.encode(cmd('G', 54))));
        p.add(new Probe("G53 then G0 X5, two lines", COMPACT.encode(new GBlockDraft(cmd('G', 53), cmd('G', 0, p('X', "5"))))));
        p.add(new Probe("M114 - expect X5.00", SPACED.encode(m114)));

        // Framing: numbered and checksummed over the bytes as sent.
        p.add(reset());
        p.add(new Probe("N1 M105 spaced", SPACED.frame(1, m105, new XorCheckSum())));
        p.add(new Probe("N2 M105 compact", COMPACT.frame(2, m105, new XorCheckSum())));
        p.add(new Probe("N3 G1 compact", COMPACT.frame(3, cmd('G', 1, p('X', "20"), p('Y', "20"), p('F', "3000")), new XorCheckSum())));
        p.add(new Probe("N4 M114 compact - expect X20 Y20", COMPACT.frame(4, m114, new XorCheckSum())));
        p.add(new Probe("N5 M105 with a tail comment, spaced", SPACED.frame(5,
                new GBlockDraft(m105, new GCommentPart(new GTailComment(" after the checksum", ";"))), new XorCheckSum())));
        p.add(new Probe("N6 M105 with a tail comment, compact", COMPACT.frame(6,
                new GBlockDraft(m105, new GCommentPart(new GTailComment("c", ";"))), new XorCheckSum())));
        p.add(new Probe("N7-N8 a two-command draft, compact", COMPACT.frame(7,
                new GBlockDraft(m105, m114, new GCommentPart(new GTailComment("two", ";"))), new XorCheckSum())));
        p.add(new Probe("N9-N10 G53 then G0 X7, framed compact",
                COMPACT.frame(9, new GBlockDraft(cmd('G', 53), cmd('G', 0, p('X', "7"))), new XorCheckSum())));
        p.add(new Probe("N11 M118 quoted, framed compact", COMPACT.frame(11, cmd('M', 118, str("framed hi")), new XorCheckSum())));
        p.add(new Probe("N12 M118 holding ';', framed", SPACED.frame(12, cmd('M', 118, str("x;y")), new XorCheckSum())));
        p.add(new Probe("N13 M105 - does the counter still agree?", SPACED.frame(13, m105, new XorCheckSum())));

        return p;
    }

    /** Every command `bareString = true` in `g/marlin/command`, its string quoted as spec 11 has it. */
    private static List<Probe> stringArgs() {
        var p = new ArrayList<Probe>();
        var m20 = cmd('M', 20, flag('L'));
        var m29 = cmd('M', 29);

        // M28/M29 - write a file; then M20 L shows the name the card got, quotes and all.
        // Marlin refuses an unnumbered line while it writes to the card, so the file's lines are framed.
        p.add(reset());
        p.add(new Probe("N1 M28 quoted, framed spaced - start writing", SPACED.frame(1, cmd('M', 28, str("strict.gco")), new XorCheckSum())));
        p.add(new Probe("  (into the file) N2 M118 quoted, framed spaced",
                SPACED.frame(2, cmd('M', 118, str("file spaced")), new XorCheckSum())));
        p.add(new Probe("  (into the file) N3 M118 quoted, framed compact",
                COMPACT.frame(3, cmd('M', 118, str("file;compact")), new XorCheckSum())));
        p.add(new Probe("N4 M29 stop writing", SPACED.frame(4, m29, new XorCheckSum())));
        p.add(new Probe("M20 L - is it STRICT.GCO, not \"STRICT.GCO\"?", SPACED.encode(m20)));

        // M23 / M33 / M32 on that file.
        p.add(new Probe("M23 quoted, compact - select the file", COMPACT.encode(cmd('M', 23, str("strict.gco")))));
        p.add(new Probe("M33 quoted, spaced - long path", SPACED.encode(cmd('M', 33, str("/STRICT.GCO")))));
        p.add(new Probe("M33 quoted, compact", COMPACT.encode(cmd('M', 33, str("/STRICT.GCO")))));
        p.add(new Probe("M32 quoted, spaced - select and print", SPACED.encode(cmd('M', 32, str("strict.gco")))));
        p.add(new Probe("M400 - let the print run", SPACED.encode(cmd('M', 400))));
        p.add(new Probe("M27 - is it done?", SPACED.encode(cmd('M', 27))));
        p.add(new Probe("M32 S0 then a quoted name, compact", COMPACT.encode(cmd('M', 32, p('S', "0"), str("strict.gco")))));
        p.add(new Probe("M400", SPACED.encode(cmd('M', 400))));
        p.add(new Probe("M32 '!name#' inside the quotes", SPACED.encode(cmd('M', 32, str("!strict.gco#")))));
        p.add(new Probe("M400", SPACED.encode(cmd('M', 400))));

        // M30 - delete it; compact, then the same name again to see the failure name it.
        p.add(new Probe("M30 quoted, compact - delete", COMPACT.encode(cmd('M', 30, str("strict.gco")))));
        p.add(new Probe("M30 quoted, spaced - already gone", SPACED.encode(cmd('M', 30, str("strict.gco")))));

        // M928 - log to a file, stop with M29, delete.
        p.add(reset());
        p.add(new Probe("N1 M928 quoted, framed compact - start logging", COMPACT.frame(1, cmd('M', 928, str("slog.gco")), new XorCheckSum())));
        p.add(new Probe("  (logged) N2 M105", SPACED.frame(2, cmd('M', 105), new XorCheckSum())));
        p.add(new Probe("N3 M29 stop logging", SPACED.frame(3, m29, new XorCheckSum())));
        p.add(new Probe("M20 L - SLOG.GCO there?", SPACED.encode(m20)));
        p.add(new Probe("M30 quoted - delete the log", SPACED.encode(cmd('M', 30, str("slog.gco")))));

        // M0/M1 - the message goes to the LCD, which the simulator mirrors as //action:notification.
        p.add(new Probe("M1 S1 then quoted, spaced", SPACED.encode(cmd('M', 1, p('S', "1"), str("m1 spaced")))));
        p.add(new Probe("M0 P500 then quoted, compact", COMPACT.encode(cmd('M', 0, p('P', "500"), str("m0 compact")))));
        p.add(new Probe("M1 S1 then a quoted ';'", SPACED.encode(cmd('M', 1, p('S', "1"), str("a;b")))));

        // M75 - the job name; M77 stops the timer again.
        p.add(new Probe("M75 quoted, spaced", SPACED.encode(cmd('M', 75, str("strict job")))));
        p.add(new Probe("M31 - timer running?", SPACED.encode(cmd('M', 31))));
        p.add(new Probe("M77 stop the timer", SPACED.encode(cmd('M', 77))));
        p.add(new Probe("M75 quoted, compact", COMPACT.encode(cmd('M', 75, str("compact job")))));
        p.add(new Probe("M77", SPACED.encode(cmd('M', 77))));

        // M117/M118 again, the cases the basic battery did not cover.
        p.add(new Probe("M117 a quoted ';'", SPACED.encode(cmd('M', 117, str("lcd;semi")))));
        p.add(new Probe("M117 an empty string - clears the message", SPACED.encode(cmd('M', 117, str("")))));
        p.add(new Probe("M118 P1 then quoted, spaced", SPACED.encode(cmd('M', 118, p('P', "1"), str("port one")))));
        p.add(new Probe("M118 P1 unquoted - the control", "M118 P1 port one"));
        p.add(new Probe("M118 P0 unquoted - the control", "M118 P0 port zero"));

        // M550 - not stock Marlin, so expect it refused.
        p.add(new Probe("M550 quoted", SPACED.encode(cmd('M', 550, str("strict-printer")))));

        // M810-M819 - store a macro quoted, run it, then clear it.
        for (int n = 810; n <= 819; n++) {
            var writer = n % 2 == 0 ? SPACED : COMPACT;
            p.add(new Probe("M" + n + " store, " + (writer == SPACED ? "spaced" : "compact"),
                    writer.encode(cmd('M', n, str("M118 macro " + n + "|M118 second")))));
        }
        p.add(new Probe("M820 report the macros", SPACED.encode(cmd('M', 820))));
        p.add(new Probe("M810 run", SPACED.encode(cmd('M', 810))));
        p.add(new Probe("M811 run", SPACED.encode(cmd('M', 811))));
        for (int n = 810; n <= 819; n++) p.add(new Probe("M" + n + " clear", SPACED.encode(cmd('M', n))));

        // M16 last: a name that does not match is a kill.
        p.add(new Probe("M16 quoted, the firmware's own name", SPACED.encode(cmd('M', 16, str("MarlinSim")))));
        p.add(new Probe("M105 - still alive?", SPACED.encode(cmd('M', 105))));

        return p;
    }
}
