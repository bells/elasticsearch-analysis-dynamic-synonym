package com.bellszhu.elasticsearch.plugin.synonym.analysis;

import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.Reader;
import java.io.StringReader;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import org.apache.hc.client5.http.classic.methods.HttpGet;
import org.apache.hc.client5.http.classic.methods.HttpHead;
import org.apache.hc.client5.http.classic.methods.HttpUriRequestBase;
import org.apache.hc.client5.http.config.ConnectionConfig;
import org.apache.hc.client5.http.config.RequestConfig;
import org.apache.hc.client5.http.impl.classic.CloseableHttpClient;
import org.apache.hc.client5.http.impl.DefaultHttpRequestRetryStrategy;
import org.apache.hc.client5.http.impl.classic.HttpClients;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManagerBuilder;
import org.apache.hc.core5.http.ClassicHttpResponse;
import org.apache.hc.core5.http.io.HttpClientResponseHandler;
import org.apache.hc.core5.http.ContentType;
import org.apache.hc.core5.http.Header;
import org.apache.hc.core5.http.HttpResponse;
import org.apache.hc.core5.http.protocol.HttpContext;
import org.apache.hc.core5.util.Timeout;
import org.apache.hc.core5.util.TimeValue;
import org.apache.lucene.analysis.Analyzer;
import org.apache.lucene.analysis.synonym.SynonymMap;

/** @author bellszhu */
public class RemoteSynonymFile implements SynonymFile {
    static final int DEFAULT_RELOAD_TIMEOUT_SECONDS = 90;
    static final long DEFAULT_MAX_BYTES = 32L * 1024 * 1024;
    private final CloseableHttpClient client;
    private final Analyzer analyzer;
    private final String location;
    private final String format;
    private final boolean expand;
    private final boolean lenient;
    private final Timeout responseTimeout;
    private final Duration reloadTimeout;
    private final long maxBytes;
    private final ScheduledExecutorService deadlines;
    private final boolean ownsDeadlines;
    private String lastModified;
    private String etag;
    private boolean retry = true;
    private final AtomicBoolean closed = new AtomicBoolean();

    RemoteSynonymFile(Analyzer analyzer, boolean expand, boolean lenient, String format, String location,
                      int reloadTimeoutSeconds, long maxBytes, ScheduledExecutorService deadlines) {
        this(analyzer, expand, lenient, format, location, Timeout.ofSeconds(60),
            Duration.ofSeconds(reloadTimeoutSeconds), maxBytes, deadlines);
    }

    RemoteSynonymFile(Analyzer analyzer, boolean expand, boolean lenient,
                      String format, String location, Timeout responseTimeout) {
        this(analyzer, expand, lenient, format, location, responseTimeout,
            Duration.ofSeconds(DEFAULT_RELOAD_TIMEOUT_SECONDS), DEFAULT_MAX_BYTES, null);
    }

    private RemoteSynonymFile(Analyzer analyzer, boolean expand, boolean lenient, String format, String location,
                              Timeout responseTimeout, Duration reloadTimeout, long maxBytes,
                              ScheduledExecutorService deadlines) {
        this.analyzer = analyzer;
        this.expand = expand;
        this.lenient = lenient;
        this.format = format;
        this.location = location;
        this.responseTimeout = responseTimeout;
        this.reloadTimeout = reloadTimeout;
        this.maxBytes = maxBytes;
        this.ownsDeadlines = deadlines == null;
        this.deadlines = ownsDeadlines ? newDeadlineScheduler() : deadlines;
        this.client = HttpClients.custom()
            .setConnectionManager(PoolingHttpClientConnectionManagerBuilder.create()
                .setDefaultConnectionConfig(ConnectionConfig.custom()
                    .setConnectTimeout(10, TimeUnit.SECONDS)
                    .setSocketTimeout(responseTimeout).build()).build())
            .setDefaultRequestConfig(RequestConfig.custom()
                .setConnectionRequestTimeout(10, TimeUnit.SECONDS)
                .setResponseTimeout(responseTimeout).build())
            .setRetryStrategy(new DefaultHttpRequestRetryStrategy(1, TimeValue.ofMilliseconds(0)) {
                @Override
                public TimeValue getRetryInterval(HttpResponse response, int execCount, HttpContext context) {
                    // Do not let an arbitrary Retry-After header stall this factory's other chains.
                    return TimeValue.ofMilliseconds(0);
                }
            })
            .build();
    }

    public static ScheduledThreadPoolExecutor newDeadlineScheduler() {
        var scheduler = new ScheduledThreadPoolExecutor(1, task -> {
            var thread = new Thread(task, "synonym-http-deadlines");
            thread.setDaemon(true);
            return thread;
        });
        scheduler.setRemoveOnCancelPolicy(true);
        return scheduler;
    }

    private static String header(ClassicHttpResponse response, String name) {
        Header value = response.getLastHeader(name);
        return value == null ? null : value.getValue();
    }

    private void ensureOpen() throws IOException {
        if (closed.get()) {
            throw new IOException("Synonym source is closed");
        }
    }

    private <T> T execute(HttpUriRequestBase request, Deadline deadline, HttpClientResponseHandler<T> handler) throws IOException {
        ensureOpen();
        ScheduledFuture<?> expiry = deadlines.schedule(request::cancel, deadline.remainingNanos(), TimeUnit.NANOSECONDS);
        try {
            T result = client.execute(request, response -> {
                try {
                    deadline.remainingNanos();
                    return handler.handleResponse(response);
                } catch (IOException | RuntimeException e) {
                    // Abort before the response is closed so a rejected body is not drained.
                    request.cancel();
                    throw e;
                }
            });
            deadline.remainingNanos();
            return result;
        } catch (IOException | RuntimeException e) {
            deadline.remainingNanos();
            ensureOpen();
            throw e;
        } finally {
            expiry.cancel(false);
        }
    }

    @Override
    public synchronized SynonymMap reloadIfChanged() throws IOException {
        Deadline deadline = new Deadline(reloadTimeout);
        return needsReload(deadline) ? load(deadline) : null;
    }

    @Override
    public synchronized boolean isNeedReloadSynonymMap() throws IOException {
        return needsReload(new Deadline(reloadTimeout));
    }

    private boolean needsReload(Deadline deadline) throws IOException {
        ensureOpen();
        if (retry) {
            return true;
        }
        HttpHead request = new HttpHead(location);
        request.setConfig(RequestConfig.custom()
            .setConnectionRequestTimeout(10, TimeUnit.SECONDS)
            .setResponseTimeout(Timeout.ofMilliseconds(Math.min(15000, responseTimeout.toMilliseconds())))
            .build());
        if (lastModified != null) {
            request.setHeader("If-Modified-Since", lastModified);
        }
        if (etag != null) {
            request.setHeader("If-None-Match", etag);
        }
        return execute(request, deadline, response -> {
            int status = response.getCode();
            if (status == 304) {
                return false;
            }
            // Some static endpoints only implement GET.
            if (status == 405 || status == 501) {
                return true;
            }
            if (status != 200) {
                throw new Failure("HEAD returned HTTP " + status);
            }
            String modified = header(response, "Last-Modified");
            String tag = header(response, "ETag");
            return (modified == null && tag == null)
                || !Objects.equals(modified, lastModified) || !Objects.equals(tag, etag);
        });
    }

    @Override
    public synchronized SynonymMap reloadSynonymMap() throws IOException {
        return load(new Deadline(reloadTimeout));
    }

    private SynonymMap load(Deadline deadline) throws IOException {
        retry = true;
        HttpGet request = new HttpGet(location);
        Loaded loaded = execute(request, deadline, response -> {
            if (response.getCode() != 200) {
                throw new Failure("GET returned HTTP " + response.getCode());
            }
            SynonymMap map;
            if (response.getEntity() == null) {
                map = SynonymRuleParser.parse(new StringReader(""), format, expand, lenient, analyzer);
            } else {
                Charset charset = StandardCharsets.UTF_8;
                String contentType = response.getEntity().getContentType();
                if (contentType != null) {
                    Charset declared = ContentType.parse(contentType).getCharset();
                    if (declared != null) {
                        charset = declared;
                    }
                }
                try (InputStream content = response.getEntity().getContent()) {
                    var input = new LimitedDictionaryStream(content, maxBytes, deadline);
                    try (Reader reader = new InputStreamReader(input, charset.newDecoder())) {
                        map = SynonymRuleParser.parse(reader, format, expand, lenient, analyzer);
                    } catch (IOException | RuntimeException e) {
                        request.cancel();
                        throw e;
                    }
                }
            }
            return new Loaded(map, header(response, "Last-Modified"), header(response, "ETag"));
        });
        // Commit validators from the same GET only after the complete response parsed successfully.
        lastModified = loaded.modified();
        etag = loaded.etag();
        retry = false;
        return loaded.map();
    }

    @Override
    public void close() throws IOException {
        // May be called while a poll is blocked in HTTP; closing the client cancels that I/O.
        if (closed.compareAndSet(false, true)) {
            try {
                client.close();
            } finally {
                if (ownsDeadlines) {
                    deadlines.shutdownNow();
                }
            }
        }
    }

    static final class Failure extends IOException {
        Failure(String reason) {
            super(reason);
        }
    }

    private static final class Deadline {
        private final long expiresAt;

        Deadline(Duration timeout) {
            expiresAt = System.nanoTime() + timeout.toNanos();
        }

        long remainingNanos() throws Failure {
            long remaining = expiresAt - System.nanoTime();
            if (remaining <= 0) {
                throw new Failure("remote reload deadline exceeded");
            }
            return remaining;
        }
    }

    // The response handler closes content after a failed read has cancelled the request.
    private static final class LimitedDictionaryStream extends InputStream {
        private final InputStream input;
        private final Deadline deadline;
        private long remaining;

        LimitedDictionaryStream(InputStream input, long limit, Deadline deadline) {
            this.input = input;
            this.remaining = limit;
            this.deadline = deadline;
        }

        @Override
        public int read() throws IOException {
            deadline.remainingNanos();
            int value = input.read();
            if (value != -1) {
                if (remaining == 0) {
                    throw new Failure("decompressed dictionary exceeds remote_max_bytes");
                }
                remaining--;
            }
            return value;
        }

        @Override
        public int read(byte[] buffer, int offset, int length) throws IOException {
            Objects.checkFromIndexSize(offset, length, buffer.length);
            if (length == 0) {
                return 0;
            }
            if (remaining == 0) {
                read(); // Reject an additional byte, while allowing EOF at the exact limit.
                return -1;
            }
            deadline.remainingNanos();
            int count = input.read(buffer, offset, (int) Math.min(remaining, length));
            if (count > 0) {
                remaining -= count;
            }
            return count;
        }
    }

    private record Loaded(SynonymMap map, String modified, String etag) {
    }
}
