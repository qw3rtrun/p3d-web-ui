package org.qw3rtrun.p3d.frontend;

import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.core.io.buffer.DataBufferUtils;

import java.nio.ByteBuffer;

/**
 * The one place a WebFlux {@code DataBuffer} becomes an {@code api} {@link ByteBuffer}.
 *
 * <p>{@code api} may name no framework - it is the vocabulary every submodel is written in - so
 * {@code GcodeFileService} takes {@code ByteBuffer}. WebFlux hands out reference-counted buffers
 * that have to be released, and this layer is the only one that knows both facts, so the copy and
 * the release belong together and belong here. One copy per chunk.
 *
 * <p>It exists as a class of its own because there are two bulk inbound paths now and they are
 * fed differently: {@code GcodeFileController}'s raw body carries netty's own pooled buffers,
 * while {@code OctoPrintController}'s multipart part carries plain heap buffers
 * ({@code DefaultDataBufferFactory.sharedInstance}, read from the temp file the multipart reader
 * spilled to - see that class's note). The copy is required either way, since
 * {@code DataBuffer#toByteBuffer(ByteBuffer)} is the only conversion that does not hand the store
 * a window onto memory this layer is about to give back.
 */
final class DataBuffers {

    private DataBuffers() {
    }

    /**
     * Copies, never wraps: a view would be a window onto memory about to be released back to the
     * pool, correct only while the store consumes it synchronously - a contract no signature here
     * can state.
     */
    static ByteBuffer copyAndRelease(DataBuffer buffer) {
        try {
            var copy = ByteBuffer.allocate(buffer.readableByteCount());
            buffer.toByteBuffer(copy);
            return copy;
        } finally {
            DataBufferUtils.release(buffer);
        }
    }
}
