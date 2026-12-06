package com.bellszhu.elasticsearch.plugin.synonym.analysis;

import java.io.IOException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.function.Supplier;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.apache.lucene.analysis.Analyzer;
import org.apache.lucene.analysis.TokenStream;
import org.apache.lucene.analysis.synonym.SynonymMap;
import org.elasticsearch.common.settings.Settings;
import org.elasticsearch.env.Environment;
import org.elasticsearch.index.IndexService.IndexCreationContext;
import org.elasticsearch.index.analysis.AnalysisMode;
import org.elasticsearch.index.analysis.CharFilterFactory;
import org.elasticsearch.index.analysis.CustomAnalyzer;
import org.elasticsearch.index.analysis.TokenFilterFactory;
import org.elasticsearch.index.analysis.TokenizerFactory;

/** @author bellszhu */
public class DynamicSynonymTokenFilterFactory implements TokenFilterFactory, AutoCloseable {
    private static final Logger logger = LogManager.getLogger("dynamic-synonym");
    private static final AtomicInteger IDS = new AtomicInteger();
    private final ScheduledThreadPoolExecutor pool;
    private final Map<ChainKey, ChainState> chains = new LinkedHashMap<>();
    private final Environment environment;
    private final String name;
    private final String location;
    private final String format;
    private final boolean expand;
    private final boolean lenient;
    private final boolean ignoreCase;
    private final int interval;
    private final int remoteReloadTimeout;
    private final long remoteMaxBytes;
    private final AnalysisMode analysisMode;
    private boolean monitoring;
    private boolean monitoringDeferred;
    private boolean closed;
    private boolean activated;
    private Runnable activationListener = () -> { };
    private Runnable closeListener = () -> { };
    private Supplier<DynamicSynonymTokenFilterFactory> reloadOwner = () -> null;
    private ScheduledExecutorService remoteDeadlines;

    public DynamicSynonymTokenFilterFactory(Environment env, String name, Settings settings) throws IOException {
        this.name = name;
        location = settings.get("synonyms_path");
        if (location == null || location.isBlank()) {
            throw new IllegalArgumentException("dynamic synonym requires a non-empty `synonyms_path`");
        }
        interval = settings.getAsInt("interval", 60);
        if (interval <= 0) {
            throw new IllegalArgumentException("dynamic synonym `interval` must be greater than zero");
        }
        remoteReloadTimeout = settings.getAsInt("remote_reload_timeout", RemoteSynonymFile.DEFAULT_RELOAD_TIMEOUT_SECONDS);
        remoteMaxBytes = settings.getAsLong("remote_max_bytes", RemoteSynonymFile.DEFAULT_MAX_BYTES);
        if (remoteReloadTimeout <= 0 || remoteMaxBytes <= 0) {
            throw new IllegalArgumentException("dynamic synonym `remote_reload_timeout` and `remote_max_bytes` must be greater than zero");
        }
        ignoreCase = settings.getAsBoolean("ignore_case", false);
        expand = settings.getAsBoolean("expand", true);
        lenient = settings.getAsBoolean("lenient", false);
        format = settings.get("format", "");
        analysisMode = settings.getAsBoolean("updateable", false) ? AnalysisMode.SEARCH_TIME : AnalysisMode.ALL;
        environment = env;
        pool = new ScheduledThreadPoolExecutor(1, task -> {
            Thread thread = new Thread(task, "monitor-synonym-Thread-" + IDS.incrementAndGet());
            thread.setDaemon(true);
            return thread;
        });
        pool.setRemoveOnCancelPolicy(true);
    }

    @Override
    public String name() {
        return name;
    }

    @Override
    public AnalysisMode getAnalysisMode() {
        return analysisMode;
    }

    @Override
    public TokenStream create(TokenStream input) {
        throw new IllegalStateException("Specialize this factory for an analysis chain first");
    }

    @Override
    public TokenFilterFactory getChainAwareTokenFilterFactory(IndexCreationContext context,
            TokenizerFactory tokenizer, List<CharFilterFactory> charFilters,
            List<TokenFilterFactory> previousTokenFilters, Function<String, TokenFilterFactory> allFilters) {
        if (context == null || context == IndexCreationContext.CREATE_INDEX) {
            activate();
            return specialize(tokenizer, charFilters, previousTokenFilters, true);
        }
        if (context == IndexCreationContext.RELOAD_ANALYZERS) {
            DynamicSynonymTokenFilterFactory owner = reloadOwner.get();
            // A native reload looks up the same configured factory in its component map.
            // Ad hoc _analyze also uses RELOAD_ANALYZERS, but its lookup creates a new factory.
            if (owner != null && allFilters.apply(name) == this) {
                return owner.stageReload(tokenizer, charFilters, previousTokenFilters);
            }
        }
        return specialize(tokenizer, charFilters, previousTokenFilters, false);
    }

    private synchronized void activate() {
        if (!activated) {
            if (closed) {
                throw new IllegalStateException("Dynamic synonym factory is closed");
            }
            activationListener.run();
            activated = true;
        }
    }

    private synchronized TokenFilterFactory specialize(
            TokenizerFactory tokenizer, List<CharFilterFactory> charFilters,
            List<TokenFilterFactory> previousTokenFilters, boolean managed) {
        if (closed) {
            throw new IllegalStateException("Dynamic synonym factory is closed");
        }
        ChainKey key = chainKey(tokenizer, charFilters, previousTokenFilters);
        ChainState existing = managed ? chains.get(key) : null;
        if (existing != null) {
            return specializedFilter(existing::snapshot);
        }

        ChainResources resources = null;
        try {
            ChainDefinition chain = chainDefinition(tokenizer, charFilters, previousTokenFilters);
            if (!managed) {
                SynonymMap initial = readOnce(chain);
                return specializedFilter(() -> initial);
            }
            SynonymMap initial;
            if (monitoringDeferred) {
                initial = readOnce(chain);
            } else {
                resources = openResources(chain);
                initial = resources.source().reloadSynonymMap();
            }
            ChainState state = new ChainState(chain, resources, initial);
            chains.put(key, state);
            if (!monitoringDeferred) {
                startMonitoring();
            }
            return specializedFilter(state::snapshot);
        } catch (IOException | RuntimeException e) {
            closeResources(resources);
            if (managed && chains.isEmpty()) {
                close();
            }
            throw loadFailure(e);
        }
    }

    private TokenFilterFactory stageReload(TokenizerFactory tokenizer, List<CharFilterFactory> charFilters,
            List<TokenFilterFactory> previousTokenFilters) {
        ChainState state;
        synchronized (this) {
            if (closed) {
                throw new IllegalStateException("Dynamic synonym factory is closed");
            }
            state = chains.get(chainKey(tokenizer, charFilters, previousTokenFilters));
        }
        if (state == null) {
            return specialize(tokenizer, charFilters, previousTokenFilters, false);
        }
        try {
            var staged = new AtomicReference<>(state.stage(chainDefinition(tokenizer, charFilters, previousTokenFilters)));
            // Elasticsearch exposes the new filter only after the entire analyzer was built successfully.
            return specializedFilter(() -> {
                StagedReload candidate = staged.get();
                if (candidate != null) {
                    state.adopt(candidate);
                    staged.compareAndSet(candidate, null);
                }
                return state.snapshot();
            });
        } catch (IOException | RuntimeException e) {
            throw loadFailure(e);
        }
    }

    private IllegalArgumentException loadFailure(Exception cause) {
        return new IllegalArgumentException("Failed to load initial synonym rules for filter " + name(), cause);
    }

    private static ChainKey chainKey(TokenizerFactory tokenizer, List<CharFilterFactory> charFilters,
            List<TokenFilterFactory> previousTokenFilters) {
        return new ChainKey(tokenizer.name(), charFilters.stream().map(CharFilterFactory::name).toList(),
            previousTokenFilters.stream().map(TokenFilterFactory::name).toList());
    }

    private static ChainDefinition chainDefinition(TokenizerFactory tokenizer, List<CharFilterFactory> charFilters,
            List<TokenFilterFactory> previousTokenFilters) {
        return new ChainDefinition(tokenizer, charFilters.toArray(CharFilterFactory[]::new),
            previousTokenFilters.stream().map(TokenFilterFactory::getSynonymFilter).toArray(TokenFilterFactory[]::new));
    }

    private ChainResources openResources(ChainDefinition chain) {
        Analyzer analyzer = new CustomAnalyzer(chain.tokenizer(), chain.charFilters(), chain.tokenFilters());
        try {
            SynonymFile source = location.startsWith("http://") || location.startsWith("https://")
                ? new RemoteSynonymFile(analyzer, expand, lenient, format, location, remoteReloadTimeout, remoteMaxBytes, remoteDeadlines)
                : new LocalSynonymFile(environment, analyzer, expand, lenient, format, location);
            return new ChainResources(analyzer, source);
        } catch (RuntimeException e) {
            analyzer.close();
            throw e;
        }
    }

    private SynonymMap readOnce(ChainDefinition chain) throws IOException {
        try (ChainResources temporary = openResources(chain)) {
            return temporary.source().reloadSynonymMap();
        }
    }

    private TokenFilterFactory specializedFilter(Supplier<SynonymMap> snapshots) {
        return new TokenFilterFactory() {
            @Override
            public String name() {
                return DynamicSynonymTokenFilterFactory.this.name();
            }

            @Override
            public TokenStream create(TokenStream input) {
                return newFilter(input, snapshots, ignoreCase);
            }

            @Override
            public TokenFilterFactory getSynonymFilter() {
                return IDENTITY_FILTER;
            }

            @Override
            public AnalysisMode getAnalysisMode() {
                return analysisMode;
            }
        };
    }

    protected TokenStream newFilter(TokenStream input, Supplier<SynonymMap> snapshots, boolean ignoreCase) {
        return new DynamicSynonymFilter(input, snapshots, ignoreCase);
    }

    public synchronized void setCloseListener(Runnable listener) {
        if (closed) {
            throw new IllegalStateException("Dynamic synonym factory is closed");
        }
        closeListener = listener;
    }

    public synchronized void setActivationListener(Runnable listener) {
        if (closed || activated) {
            throw new IllegalStateException("Dynamic synonym factory is already active or closed");
        }
        activationListener = listener;
    }

    public synchronized void deferMonitoring(Runnable listener) {
        setActivationListener(listener);
        monitoringDeferred = true;
    }

    public synchronized void startMonitoring() {
        if (closed || monitoring || chains.isEmpty()) {
            return;
        }
        monitoringDeferred = false;
        pool.scheduleWithFixedDelay(this::reloadSynonyms, interval, interval, TimeUnit.SECONDS);
        monitoring = true;
    }

    public void setReloadOwner(Supplier<DynamicSynonymTokenFilterFactory> owner) {
        reloadOwner = owner;
    }

    public void setRemoteDeadlines(ScheduledExecutorService deadlines) {
        remoteDeadlines = deadlines;
    }

    void reloadSynonyms() {
        List<ChainState> current;
        synchronized (this) {
            if (closed) {
                return;
            }
            current = new ArrayList<>(chains.values());
        }
        for (ChainState state : current) {
            state.reload();
        }
    }

    @Override
    public void close() {
        List<ChainState> current;
        synchronized (this) {
            if (closed) {
                return;
            }
            closed = true;
            pool.shutdownNow();
            current = new ArrayList<>(chains.values());
            chains.clear();
        }
        try {
            for (ChainState state : current) {
                state.close();
            }
        } finally {
            closeListener.run();
        }
    }

    private record ChainKey(String tokenizer, List<String> charFilters, List<String> tokenFilters) { }

    private record ChainDefinition(TokenizerFactory tokenizer, CharFilterFactory[] charFilters,
                                   TokenFilterFactory[] tokenFilters) { }

    private record ChainResources(Analyzer analyzer, SynonymFile source) implements AutoCloseable {
        @Override
        public void close() throws IOException {
            try (analyzer) {
                source.close();
            }
        }
    }

    private record LoadedMap(SynonymMap map, Instant loadedAt, long sequence) { }
    private record StagedReload(LoadedMap loaded, ChainDefinition definition) { }
    private record Snapshot(LoadedMap loaded, ChainDefinition definition, long adoptedSequence) { }

    private void closeResources(ChainResources resources) {
        if (resources != null) {
            try {
                resources.close();
            } catch (IOException | RuntimeException e) {
                logger.warn("Failed to close synonym resources for filter {}", name());
            }
        }
    }

    private final class ChainState implements AutoCloseable {
        private final AtomicReference<Snapshot> published;
        private volatile ChainResources resources;
        private volatile ChainResources loadingCandidate;
        private volatile boolean stopped;
        private ChainDefinition openedDefinition;
        private long sequence;
        private boolean forceReload;

        private ChainState(ChainDefinition definition, ChainResources resources, SynonymMap initial) {
            published = new AtomicReference<>(new Snapshot(new LoadedMap(initial, Instant.now(), 0), definition, 0));
            this.resources = resources;
            openedDefinition = definition;
        }

        private SynonymMap snapshot() {
            return published.get().loaded().map();
        }

        private synchronized StagedReload stage(ChainDefinition definition) throws IOException {
            try (ChainResources candidate = openResources(definition)) {
                loadingCandidate = candidate;
                if (stopped) {
                    throw new IOException("Synonym chain is closed");
                }
                SynonymMap map = candidate.source().reloadSynonymMap();
                return new StagedReload(new LoadedMap(map, Instant.now(), ++sequence), definition);
            } catch (IOException | RuntimeException e) {
                forceReload = true;
                throw e;
            } finally {
                loadingCandidate = null;
            }
        }

        private void adopt(StagedReload candidate) {
            Snapshot current = published.get();
            while (!stopped && candidate.loaded().sequence() > current.adoptedSequence()) {
                boolean oldParserPolled = current.loaded().sequence() > candidate.loaded().sequence();
                // A newer poll from the old definition may use different preceding analysis components.
                var next = new Snapshot(candidate.loaded(), candidate.definition(), candidate.loaded().sequence());
                if (published.compareAndSet(current, next)) {
                    try {
                        pool.execute(() -> {
                            discardReplacedResources();
                            if (oldParserPolled) {
                                reload();
                            }
                        });
                    } catch (RejectedExecutionException e) {
                        if (!pool.isShutdown()) {
                            throw e;
                        }
                    }
                    return;
                }
                current = published.get();
            }
        }

        private synchronized void discardReplacedResources() {
            if (openedDefinition != published.get().definition()) {
                releaseResources();
            }
        }

        private synchronized void reload() {
            if (stopped) {
                return;
            }
            Snapshot before = published.get();
            try {
                if (openedDefinition != before.definition()) {
                    releaseResources();
                }
                if (resources == null) {
                    resources = openResources(before.definition());
                    openedDefinition = before.definition();
                }
                if (stopped) {
                    return;
                }
                SynonymFile source = resources.source();
                SynonymMap next = forceReload ? source.reloadSynonymMap() : source.reloadIfChanged();
                forceReload = false;
                if (next != null && !stopped) {
                    var loaded = new LoadedMap(next, Instant.now(), ++sequence);
                    if (published.compareAndSet(before, new Snapshot(loaded, before.definition(), before.adoptedSequence()))) {
                        logger.debug("Reloaded synonym filter {} at {}", name(), loaded.loadedAt());
                    }
                }
            } catch (Exception e) {
                if (!stopped) {
                    // Parser errors and HTTP exceptions can include rule contents or credential-bearing URLs.
                    String reason = e instanceof RemoteSynonymFile.Failure ? e.getMessage() : e.getClass().getSimpleName();
                    logger.warn("Keeping previous rules for synonym filter {} after {}; last successful load {}",
                        name(), reason, published.get().loaded().loadedAt());
                }
            }
        }

        @Override
        public void close() {
            stopped = true;
            cancelSource(loadingCandidate);
            cancelSource(resources);
            synchronized (this) {
                releaseResources();
            }
        }

        private void releaseResources() {
            closeResources(resources);
            resources = null;
            openedDefinition = null;
        }

        private void cancelSource(ChainResources current) {
            if (current != null) {
                try {
                    current.source().close();
                } catch (IOException | RuntimeException e) {
                    logger.warn("Failed to close synonym source for filter {}", name());
                }
            }
        }
    }
}
