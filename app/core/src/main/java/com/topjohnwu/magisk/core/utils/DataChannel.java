package com.topjohnwu.magisk.core.utils;

import java.io.EOFException;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.net.InetAddress;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.channels.Channels;
import java.nio.channels.ClosedChannelException;
import java.nio.channels.FileChannel;
import java.nio.channels.NonWritableChannelException;
import java.nio.channels.SeekableByteChannel;
import java.util.HashSet;
import java.util.Set;
import java.util.regex.Pattern;

import javax.net.SocketFactory;

import okhttp3.Call;
import okhttp3.ConnectionPool;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;

public abstract class DataChannel implements SeekableByteChannel {
    protected static final int RANDOM_READ_CACHE_SIZE = 16 * 1024;
    private static final int SEQ_READ_CACHE_SIZE = 1024 * 1024;
    private static final int SEQ_READ_THRESHOLD = 1024;
    private static final int DIRECT_READ_THRESHOLD = 512 * 1024;

    protected final long startOffset;
    protected long size;

    private long position = 0;
    private boolean open = true;

    protected byte[] cache = null;
    protected long cacheStart = -1;

    protected DataChannel(long startOffset, long size) {
        this.startOffset = startOffset;
        this.size = size;
    }

    protected void checkSlice(long offset, long length) {
        if (!open) throw new IllegalStateException("Closed channel");
        if (offset < 0 || length <= 0 || offset > size || length > size - offset) {
            throw new IllegalArgumentException("Invalid slice parameters");
        }
    }

    protected long streamSize(long offset, long length) throws IOException {
        if (!open) throw new ClosedChannelException();
        if (offset < 0 || offset > size || length < 0) throw new IOException("Invalid stream range");
        return Math.min(size - offset, length);
    }

    public abstract DataChannel slice(long offset, long sliceSize);

    public abstract InputStream stream(long offset, long sliceSize) throws IOException;

    /**
     * Create an InputStream of the entire channel. The caller must close it.
     */
    public InputStream stream() throws IOException {
        return stream(0, size);
    }

    @Override
    public int read(ByteBuffer dst) throws IOException {
        var bytesRead = read(dst, position);
        if (bytesRead > 0) {
            position += bytesRead;
        }
        return bytesRead;
    }

    public int read(ByteBuffer dst, long position) throws IOException {
        if (!open) throw new ClosedChannelException();
        if (position < 0) {
            throw new IllegalArgumentException("Position out of bounds: " + position);
        }
        int requestSize = dst.remaining();
        if (requestSize == 0) return 0;
        if (position >= size) return -1;

        if (requestSize > DIRECT_READ_THRESHOLD) {
            return handleLargeRead(dst, position);
        }

        int totalBytesRead = 0;
        if (isCacheHit(position, 1)) {
            int bytesFromCache = readFromCache(dst, position);
            totalBytesRead += bytesFromCache;
            position += bytesFromCache;
        }

        if (dst.hasRemaining() && position < size) {
            loadCache(position, requestSize);
            if (isCacheHit(position, dst.remaining())) {
                totalBytesRead += readFromCache(dst, position);
            } else {
                totalBytesRead += readDirectly(dst, position);
            }
        }

        return totalBytesRead;
    }

    private int handleLargeRead(ByteBuffer dst, long position) throws IOException {
        int bytesFromCache = 0;
        if (isCacheHit(position, 1)) {
            bytesFromCache = readFromCache(dst, position);
            position += bytesFromCache;
        }

        if (dst.hasRemaining() && position < size) {
            int directBytesRead = readDirectly(dst, position);
            return bytesFromCache + directBytesRead;
        } else {
            return bytesFromCache;
        }
    }

    private void loadCache(long requestPos, int requestSize) throws IOException {
        int cacheSize;
        long cacheStart;

        var lastCacheEnd = cache != null ? this.cacheStart + cache.length : -1;
        if (requestSize > SEQ_READ_THRESHOLD || lastCacheEnd == requestPos) {
            cacheSize = SEQ_READ_CACHE_SIZE;
            cacheStart = requestPos;
        } else {
            cacheSize = RANDOM_READ_CACHE_SIZE;
            cacheStart = Math.max(0, requestPos - cacheSize / 2);
        }

        loadCacheAt(cacheStart, cacheSize);
    }

    private void loadCacheAt(long cacheStart, int cacheSize) throws IOException {
        long maxEnd = cacheStart + Math.min(size - cacheStart, cacheSize);
        cacheStart = Math.max(0, maxEnd - cacheSize);

        var buffer = ByteBuffer.allocate((int) (maxEnd - cacheStart));
        var bytesRead = readDirectly(buffer, cacheStart);
        if (bytesRead != buffer.capacity()) {
            throw new IOException("Failed to fill cache.");
        }

        cache = buffer.array();
        this.cacheStart = cacheStart;
    }

    private boolean isCacheHit(long pos, int bytesToRead) {
        if (cache == null) return false;
        long cacheEnd = cacheStart + cache.length;
        long readEnd = pos + Math.min(size - pos, bytesToRead);
        return pos >= cacheStart && readEnd <= cacheEnd;
    }

    private int readFromCache(ByteBuffer dst, long position) {
        long relativePos = position - cacheStart;
        int available = (int) Math.min(dst.remaining(), cache.length - relativePos);

        dst.put(cache, (int) relativePos, available);

        return available;
    }

    private int readDirectly(ByteBuffer dst, long position) throws IOException {
        try (var channel = Channels.newChannel(stream(position, dst.remaining()))) {
            int expected = (int) Math.min(size - position, dst.remaining());
            int totalBytesRead = 0;
            while (totalBytesRead < expected) {
                int bytesRead = channel.read(dst);
                if (bytesRead <= 0) throw new EOFException("Truncated image");
                totalBytesRead += bytesRead;
            }

            return totalBytesRead;
        }
    }

    @Override
    public long position() {
        return position;
    }

    @Override
    public DataChannel position(long newPosition) throws IOException {
        if (!open) throw new ClosedChannelException();
        if (newPosition < 0) {
            throw new IllegalArgumentException("Position out of bounds: " + newPosition);
        }
        position = newPosition;
        return this;
    }

    @Override
    public long size() {
        return size;
    }

    @Override
    public boolean isOpen() {
        return open;
    }

    @Override
    public void close() throws IOException {
        open = false;
        cache = null;
    }

    @Override
    public int write(ByteBuffer src) {
        throw new NonWritableChannelException();
    }

    @Override
    public DataChannel truncate(long size) {
        throw new NonWritableChannelException();
    }

    public static class File extends DataChannel {
        private final FileChannel fileChannel;
        private final boolean ownership;

        public File(FileChannel fileChannel) throws IOException {
            this(fileChannel, true, 0, fileChannel.size());
        }

        private File(FileChannel fileChannel, boolean ownership, long startOffset, long size) {
            super(startOffset, size);
            this.fileChannel = fileChannel;
            this.ownership = ownership;
        }

        @Override
        public File slice(long offset, long sliceSize) {
            checkSlice(offset, sliceSize);
            return new File(fileChannel, false, startOffset + offset, sliceSize);
        }

        @Override
        public InputStream stream(long offset, long sliceSize) throws IOException {
            long length = streamSize(offset, sliceSize);
            // A ZIP reader and its entry streams may be interleaved. Positional reads
            // leave the other readers and the descriptor's current position alone.
            return new InputStream() {
                private long cursor;
                private final byte[] single = new byte[1];

                @Override
                public int read() throws IOException {
                    return read(single, 0, 1) < 0 ? -1 : single[0] & 0xff;
                }

                @Override
                public int read(byte[] b, int off, int len) throws IOException {
                    if (len == 0) return 0;
                    if (cursor >= length) return -1;
                    int n = fileChannel.read(ByteBuffer.wrap(b, off, (int) Math.min(length - cursor, len)),
                            startOffset + offset + cursor);
                    if (n <= 0) throw new EOFException("Truncated image");
                    cursor += n;
                    return n;
                }
            };
        }

        @Override
        public void close() throws IOException {
            super.close();
            if (ownership) {
                fileChannel.close();
            }
        }
    }

    public static class Http extends DataChannel {
        private static final Pattern RANGE = Pattern.compile("bytes ([0-9]+)-([0-9]+)/([0-9]+)", Pattern.CASE_INSENSITIVE);
        // A ZIP reader may hold several streams on different slices of the same image.
        // Track each call from before execute() until the response body is closed.
        public static final class Requests {
            private final Set<Call> active = new HashSet<>();
            private final Set<Socket> sockets = new HashSet<>();
            private final ConnectionPool pool = new ConnectionPool();
            private volatile boolean cancelled;

            private void checkActive() throws InterruptedIOException {
                if (cancelled || Thread.currentThread().isInterrupted()) {
                    throw new InterruptedIOException("Image read cancelled");
                }
            }

            private synchronized void start(Call call) throws InterruptedIOException {
                checkActive();
                active.add(call);
            }

            private void finish(Call call) {
                synchronized (this) {
                    active.remove(call);
                    if (!cancelled || !active.isEmpty()) return;
                }
                // The final response may have been in use during the first eviction.
                pool.evictAll();
            }

            // Android can keep a native TLS read blocked after Call.cancel(). Keep
            // the raw sockets local to one image, including any nested ranges.
            private synchronized Socket track(Socket socket) throws IOException {
                if (cancelled) {
                    socket.close();
                    throw new InterruptedIOException("Image read cancelled");
                }
                for (var it = sockets.iterator(); it.hasNext();) {
                    if (it.next().isClosed()) it.remove();
                }
                sockets.add(socket);
                return socket;
            }

            private OkHttpClient forImage(OkHttpClient client) {
                SocketFactory delegate = client.socketFactory();
                SocketFactory factory = new SocketFactory() {
                    @Override public Socket createSocket() throws IOException {
                        return track(delegate.createSocket());
                    }
                    @Override public Socket createSocket(String host, int port) throws IOException {
                        return track(delegate.createSocket(host, port));
                    }
                    @Override public Socket createSocket(InetAddress host, int port) throws IOException {
                        return track(delegate.createSocket(host, port));
                    }
                    @Override public Socket createSocket(String host, int port, InetAddress local, int bind)
                            throws IOException {
                        return track(delegate.createSocket(host, port, local, bind));
                    }
                    @Override public Socket createSocket(InetAddress host, int port, InetAddress local, int bind)
                            throws IOException {
                        return track(delegate.createSocket(host, port, local, bind));
                    }
                };
                // Keep TLS, hostname verification and the caller's other settings.
                return client.newBuilder().connectionPool(pool).socketFactory(factory).build();
            }

            public void cancel() {
                final Call[] pending;
                final Socket[] connections;
                synchronized (this) {
                    if (cancelled) return;
                    cancelled = true;
                    pending = active.toArray(new Call[0]);
                    connections = sockets.toArray(new Socket[0]);
                    sockets.clear();
                }
                if (pending.length != 0) {
                    for (Socket socket : connections) {
                        if (socket.isConnected() && !socket.isClosed()) {
                            try {
                                socket.shutdownInput();
                            } catch (IOException closed) {
                                // The peer can disconnect concurrently. Still cancel every call.
                            }
                        }
                    }
                }
                for (Call call : pending) call.cancel();
                pool.evictAll();
            }
        }

        private final OkHttpClient client;
        private final String url;
        private final Requests requests;
        private final boolean owner;
        private long total;
        private String etag;

        public Http(OkHttpClient client, String url) throws IOException {
            this(client, url, new Requests());
        }

        public Http(OkHttpClient client, String url, Requests requests) throws IOException {
            super(0, 0);
            this.client = requests.forImage(client);
            this.url = url;
            this.requests = requests;
            owner = true;
            try (InputStream body = request(0, RANDOM_READ_CACHE_SIZE)) {
                size = total;
                cacheStart = 0;
                cache = new byte[(int) Math.min(size, RANDOM_READ_CACHE_SIZE)];
                int pos = 0;
                while (pos < cache.length) {
                    int n = body.read(cache, pos, cache.length - pos);
                    if (n <= 0) throw new EOFException("Truncated HTTP range");
                    pos += n;
                }
            } catch (IOException | RuntimeException e) {
                requests.cancel();
                throw e;
            }
        }

        private Http(Http source, long offset, long length) {
            super(source.startOffset + offset, length);
            client = source.client;
            url = source.url;
            requests = source.requests;
            owner = false;
            total = source.total;
            etag = source.etag;
        }

        @Override
        public Http slice(long offset, long sliceSize) {
            checkSlice(offset, sliceSize);
            return new Http(this, offset, sliceSize);
        }

        @Override
        public void close() throws IOException {
            super.close();
            if (owner) requests.cancel();
        }

        @Override
        public int read(ByteBuffer dst, long position) throws IOException {
            if (!isOpen()) throw new ClosedChannelException();
            requests.checkActive();
            return super.read(dst, position);
        }

        private InputStream request(long start, long length) throws IOException {
            var builder = new Request.Builder().url(url)
                    .header("Accept-Encoding", "identity")
                    .header("Range", "bytes=" + start + "-" + (start + length - 1));
            if (etag != null) builder.header("If-Range", etag);
            Call call = client.newCall(builder.build());
            requests.start(call);
            Response response = null;
            boolean opened = false;
            try {
                response = call.execute();
                requests.checkActive();
                if (response.code() != 206) {
                    throw new IOException("Expected a byte range, got HTTP " + response.code());
                }
                if (response.headers("Content-Range").size() != 1 || response.headers("ETag").size() > 1) {
                    throw new IOException("Missing or ambiguous range headers");
                }
                for (String encoding : response.headers("Content-Encoding")) {
                    if (!encoding.equalsIgnoreCase("identity")) {
                        throw new IOException("Encoded HTTP range");
                    }
                }
                for (String type : response.headers("Content-Type")) {
                    if (type.split(";", 2)[0].trim().equalsIgnoreCase("multipart/byteranges")) {
                        throw new IOException("Expected a single HTTP range");
                    }
                }
                var contentRange = response.header("Content-Range");
                var match = RANGE.matcher(contentRange == null ? "" : contentRange);
                if (!match.matches()) throw new IOException("Invalid Content-Range");
                long size = Long.parseLong(match.group(3));
                long count = Math.min(length, size - start);
                long declared = response.body().contentLength();
                if (size <= start || (total != 0 && size != total)
                        || Long.parseLong(match.group(1)) != start
                        || Long.parseLong(match.group(2)) != start + count - 1
                        || (declared != -1 && declared != count)) {
                    throw new IOException("Unexpected HTTP range");
                }
                String tag = response.header("ETag");
                if (etag != null && !etag.equals(tag)) {
                    throw new IOException("Remote image changed");
                }
                if (total == 0 && tag != null && !tag.startsWith("W/")) etag = tag;
                total = size;
                var stream = rangeStream(call, response, count);
                opened = true;
                return stream;
            } catch (NumberFormatException e) {
                throw new IOException("Invalid Content-Range", e);
            } finally {
                if (!opened) {
                    try {
                        if (response != null) response.close();
                    } finally {
                        requests.finish(call);
                    }
                }
            }
        }

        @Override
        public InputStream stream(long offset, long sliceSize) throws IOException {
            long length = streamSize(offset, sliceSize);
            if (length == 0) return new java.io.ByteArrayInputStream(new byte[0]);
            return request(startOffset + offset, length);
        }

        private InputStream rangeStream(Call call, Response response, long length) {
            return new FilterInputStream(response.body().byteStream()) {
                private long remaining = length;
                private final byte[] single = new byte[1];

                @Override
                public int read() throws IOException {
                    return read(single, 0, 1) < 0 ? -1 : single[0] & 0xff;
                }

                @Override
                public int read(byte[] b, int off, int len) throws IOException {
                    if (len == 0) return 0;
                    requests.checkActive();
                    if (remaining == 0) return -1;
                    int n = in.read(b, off, (int) Math.min(remaining, len));
                    if (n <= 0) throw new EOFException("Truncated HTTP range");
                    consume(n);
                    return n;
                }

                @Override
                public long skip(long n) throws IOException {
                    requests.checkActive();
                    long skipped = in.skip(Math.max(0, Math.min(n, remaining)));
                    consume(skipped);
                    return skipped;
                }

                private void consume(long count) throws IOException {
                    requests.checkActive();
                    remaining -= count;
                    // A positional read can close at the exact boundary without
                    // asking for EOF. Verify even a chunked response right here.
                    if (remaining == 0 && in.read() != -1) throw new IOException("Oversized HTTP range");
                }

                @Override
                public void close() {
                    try {
                        response.close();
                    } finally {
                        requests.finish(call);
                    }
                }
            };
        }
    }
}
