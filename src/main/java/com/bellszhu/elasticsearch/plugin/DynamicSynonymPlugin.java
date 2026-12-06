package com.bellszhu.elasticsearch.plugin;

import static org.elasticsearch.plugins.AnalysisPlugin.requiresAnalysisSettings;

import java.io.IOException;
import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.concurrent.ScheduledThreadPoolExecutor;

import org.elasticsearch.index.Index;
import org.elasticsearch.index.IndexModule;
import org.elasticsearch.index.IndexService;
import org.elasticsearch.index.IndexSettings;
import org.elasticsearch.index.shard.IndexEventListener;
import org.elasticsearch.indices.cluster.IndexRemovalReason;
import org.elasticsearch.indices.analysis.AnalysisModule.AnalysisProvider;
import org.elasticsearch.index.analysis.TokenFilterFactory;
import org.elasticsearch.plugins.AnalysisPlugin;
import org.elasticsearch.plugins.Plugin;

import com.bellszhu.elasticsearch.plugin.synonym.analysis.DynamicSynonymGraphTokenFilterFactory;
import com.bellszhu.elasticsearch.plugin.synonym.analysis.DynamicSynonymTokenFilterFactory;
import com.bellszhu.elasticsearch.plugin.synonym.analysis.RemoteSynonymFile;

/** @author bellszhu */
public class DynamicSynonymPlugin extends Plugin implements AnalysisPlugin {
    private final Map<Index, List<DynamicSynonymTokenFilterFactory>> factories = new HashMap<>();
    private final Map<IndexSettings, WeakReference<List<DynamicSynonymTokenFilterFactory>>> pending = new WeakHashMap<>();
    private final ScheduledThreadPoolExecutor remoteDeadlines = RemoteSynonymFile.newDeadlineScheduler();
    private boolean closed;

    @Override
    public Map<String, AnalysisProvider<TokenFilterFactory>> getTokenFilters() {
        return Map.of(
            "dynamic_synonym", requiresAnalysisSettings((indexSettings, env, name, settings) ->
                prepare(indexSettings, new DynamicSynonymTokenFilterFactory(env, name, settings))),
            "dynamic_synonym_graph", requiresAnalysisSettings((indexSettings, env, name, settings) ->
                prepare(indexSettings, new DynamicSynonymGraphTokenFilterFactory(env, name, settings)))
        );
    }

    private synchronized <T extends DynamicSynonymTokenFilterFactory> T prepare(IndexSettings settings, T factory) {
        Index index = settings.getIndex();
        var reference = pending.get(settings);
        var candidates = reference == null ? null : reference.get();
        if (candidates == null) {
            factory.setActivationListener(() -> register(index, factory));
        } else {
            factory.deferMonitoring(() -> candidates.add(factory));
        }
        factory.setReloadOwner(() -> findFactory(index, factory.name()));
        factory.setRemoteDeadlines(remoteDeadlines);
        return factory;
    }

    private synchronized DynamicSynonymTokenFilterFactory findFactory(Index index, String name) {
        return factories.getOrDefault(index, List.of()).stream()
            .filter(factory -> factory.name().equals(name)).findFirst().orElse(null);
    }

    private synchronized void register(Index index, DynamicSynonymTokenFilterFactory factory) {
        if (closed) {
            factory.close();
            throw new IllegalStateException("Dynamic synonym plugin is closed");
        }
        factory.setCloseListener(() -> unregister(index, factory));
        factories.computeIfAbsent(index, ignored -> new ArrayList<>()).add(factory);
    }

    private synchronized void unregister(Index index, DynamicSynonymTokenFilterFactory factory) {
        List<DynamicSynonymTokenFilterFactory> registered = factories.get(index);
        if (registered != null) {
            registered.remove(factory);
            if (registered.isEmpty()) {
                factories.remove(index);
            }
        }
    }

    @Override
    public void onIndexModule(IndexModule module) {
        IndexSettings settings = module.indexSettings();
        List<DynamicSynonymTokenFilterFactory> candidates = Collections.synchronizedList(new ArrayList<>());
        synchronized (this) {
            // Temporary services never call afterIndexCreated. Only their listener owns this list.
            pending.put(settings, new WeakReference<>(candidates));
        }
        module.addIndexEventListener(new IndexEventListener() {
            @Override
            public void afterIndexCreated(IndexService service) {
                synchronized (DynamicSynonymPlugin.this) {
                    pending.remove(settings);
                }
                for (DynamicSynonymTokenFilterFactory factory : List.copyOf(candidates)) {
                    register(service.index(), factory);
                    factory.startMonitoring();
                }
                candidates.clear();
            }

            @Override
            public void afterIndexRemoved(Index index, IndexSettings settings, IndexRemovalReason reason) {
                closeIndex(index);
            }
        });
    }

    void closeIndex(Index index) {
        List<DynamicSynonymTokenFilterFactory> removed;
        synchronized (this) {
            removed = factories.remove(index);
        }
        if (removed != null) {
            removed.forEach(DynamicSynonymTokenFilterFactory::close);
        }
    }

    @Override
    public void close() throws IOException {
        List<DynamicSynonymTokenFilterFactory> remaining;
        synchronized (this) {
            closed = true;
            remaining = factories.values().stream().flatMap(List::stream).toList();
            factories.clear();
            pending.clear();
        }
        try {
            remaining.forEach(DynamicSynonymTokenFilterFactory::close);
        } finally {
            remoteDeadlines.shutdownNow();
            super.close();
        }
    }
}
