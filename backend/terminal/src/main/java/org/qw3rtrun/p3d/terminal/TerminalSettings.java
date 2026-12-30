package org.qw3rtrun.p3d.terminal;

import java.time.Duration;

/**
 * How long a dial may take, and how long a supervised link may stay silent - issue #228, a
 * half-open link nothing noticed. {@code :app} binds both as {@code p3d.terminal.connect-timeout}
 * and {@code p3d.terminal.silence-limit}.
 *
 * <p><strong>Connect timeout, 5 s.</strong> Netty's default is 30 s, which is half a minute of
 * {@code CONNECTING} per attempt against a bridge that lost power; a loopback or LAN dial completes
 * in milliseconds, and {@code ConnectionPolicy}'s backoff is what spaces the retries, not this.
 *
 * <p><strong>Silence limit, 15 s.</strong> Armed only once the firmware has proved it reports on its
 * own once a second ({@code M155 S1}, see {@link HostTerminal}'s <em>silence watchdog</em>), so it is
 * fifteen missed reports. Smaller costs a host-streamed print on every Wi-Fi hiccup TCP would have
 * ridden out; larger is longer showing a dead machine as linked. Zero or negative turns it off.
 *
 * @param connectTimeout how long a TCP connect may take before the attempt fails
 * @param silenceLimit   how long a supervised link may say nothing before it is closed as lost
 */
public record TerminalSettings(Duration connectTimeout, Duration silenceLimit) {

    public static final Duration DEFAULT_CONNECT_TIMEOUT = Duration.ofSeconds(5);

    public static final Duration DEFAULT_SILENCE_LIMIT = Duration.ofSeconds(15);

    public static TerminalSettings standard() {
        return new TerminalSettings(DEFAULT_CONNECT_TIMEOUT, DEFAULT_SILENCE_LIMIT);
    }

    /** Whether the silence watchdog is on at all. */
    public boolean supervisesSilence() {
        return silenceLimit != null && silenceLimit.isPositive();
    }
}
