package com.bellszhu.elasticsearch.plugin.synonym.analysis;

import static com.bellszhu.elasticsearch.plugin.synonym.analysis.SynonymTestSupport.environment;
import static com.bellszhu.elasticsearch.plugin.synonym.analysis.SynonymTestSupport.terms;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;

import com.bellszhu.elasticsearch.plugin.DynamicSynonymPlugin;
import java.nio.file.Files;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import org.apache.lucene.analysis.CharArraySet;
import org.apache.lucene.analysis.StopFilter;
import org.apache.lucene.analysis.TokenStream;
import org.elasticsearch.action.admin.indices.analyze.AnalyzeAction;
import org.elasticsearch.action.admin.indices.analyze.TransportAnalyzeAction;
import org.elasticsearch.cluster.metadata.IndexMetadata;
import org.elasticsearch.common.logging.internal.LoggerFactoryImpl;
import org.elasticsearch.common.settings.Settings;
import org.elasticsearch.index.IndexService.IndexCreationContext;
import org.elasticsearch.index.IndexSettings;
import org.elasticsearch.index.IndexVersion;
import org.elasticsearch.index.analysis.CustomAnalyzer;
import org.elasticsearch.index.analysis.NameOrDefinition;
import org.elasticsearch.index.analysis.ReloadableCustomAnalyzer;
import org.elasticsearch.index.analysis.TokenFilterFactory;
import org.elasticsearch.indices.analysis.AnalysisModule;
import org.elasticsearch.indices.analysis.AnalysisModule.AnalysisProvider;
import org.elasticsearch.logging.internal.spi.LoggerFactory;
import org.elasticsearch.plugins.AnalysisPlugin;
import org.elasticsearch.plugins.scanners.StablePluginsRegistry;
import org.junit.BeforeClass;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class DynamicSynonymLifecycleTest {
    @Rule public TemporaryFolder temp = new TemporaryFolder();

    @BeforeClass
    public static void initializeHostLogging() {
        if (LoggerFactory.provider() == null) {
            LoggerFactory.setInstance(new LoggerFactoryImpl());
        }
    }

    @Test
    public void temporaryAnalyzeDoesNotStartPollers() throws Exception {
        var env = environment(temp.getRoot().toPath());
        Files.writeString(env.configDir().resolve("rules.txt"), "a => b");
        try (var plugin = new DynamicSynonymPlugin();
             var registry = new AnalysisModule(env, List.of(plugin), new StablePluginsRegistry()).getAnalysisRegistry()) {
            Set<Long> before = pollers();
            for (String kind : List.of("dynamic_synonym", "dynamic_synonym_graph")) {
                var request = new AnalyzeAction.Request().text("a").tokenizer("standard")
                    .addTokenFilter(Map.of("type", kind, "synonyms_path", "rules.txt"));
                assertEquals("b", TransportAnalyzeAction.analyze(request, registry, null, 100).getTokens().getFirst().getTerm());
            }
            assertEquals(Set.of(), pollersStartedSince(before));
        }
    }

    @Test
    public void namedAdHocAnalysisAndNativeReloadDoNotAccumulatePollers() throws Exception {
        var env = environment(temp.getRoot().toPath());
        var rules = env.configDir().resolve("rules.txt");
        for (String kind : List.of("dynamic_synonym", "dynamic_synonym_graph")) {
            Files.writeString(rules, "a => first");
            var index = indexSettings(kind);
            try (var plugin = new DynamicSynonymPlugin();
                 var registry = new AnalysisModule(env, List.of(plugin), new StablePluginsRegistry()).getAnalysisRegistry()) {
                Set<Long> before = pollers();
                try (var analyzers = registry.build(IndexCreationContext.CREATE_INDEX, index)) {
                    var search = analyzers.get("search_rules");
                    Set<Long> active = pollersStartedSince(before);
                    assertEquals(1, active.size());
                    assertEquals(List.of("first"), terms(search, "a"));
                    Files.writeString(rules, "a => reloaded");
                    assertEquals(List.of("search_rules"), analyzers.reload(registry, index, null, false));
                    assertEquals(List.of("reloaded"), terms(search, "a"));
                    assertEquals(List.of("search_rules"), analyzers.reload(registry, index, null, false));
                    assertEquals(active, pollersStartedSince(before));

                    Files.writeString(rules, "a => ad_hoc");
                    try (var temporary = registry.buildCustomAnalyzer(IndexCreationContext.RELOAD_ANALYZERS, index, false,
                            new NameOrDefinition("standard"), List.of(), List.of(new NameOrDefinition("rules")))) {
                        assertEquals(List.of("ad_hoc"), terms(temporary, "a"));
                    }
                    assertEquals(List.of("reloaded"), terms(search, "a"));
                    assertEquals(active, pollersStartedSince(before));

                    Files.writeString(rules, "a => b => c");
                    assertThrows(IllegalArgumentException.class, () -> analyzers.reload(registry, index, null, false));
                    assertEquals(List.of("reloaded"), terms(search, "a"));
                    assertEquals(active, pollersStartedSince(before));
                }
            }
        }
    }

    @Test
    public void failedNativeReloadLeavesEarlierFiltersOnTheirPreviousMap() throws Exception {
        var env = environment(temp.getRoot().toPath());
        var first = env.configDir().resolve("rules.txt");
        var second = env.configDir().resolve("second.txt");
        Files.writeString(first, "a => first");
        Files.writeString(second, "other => last");
        var configured = indexSettings("dynamic_synonym_graph");
        Settings settings = Settings.builder().put(configured.getSettings())
            .put("index.analysis.filter.second.type", "dynamic_synonym_graph")
            .put("index.analysis.filter.second.synonyms_path", "second.txt")
            .put("index.analysis.filter.second.interval", 3600)
            .putList("index.analysis.analyzer.search_rules.filter", "rules", "second").build();
        var index = new IndexSettings(IndexMetadata.builder("test").settings(settings).build(), Settings.EMPTY);
        try (var plugin = new DynamicSynonymPlugin();
             var registry = new AnalysisModule(env, List.of(plugin), new StablePluginsRegistry()).getAnalysisRegistry();
             var analyzers = registry.build(IndexCreationContext.CREATE_INDEX, index)) {
            var search = analyzers.get("search_rules");
            assertEquals(List.of("first"), terms(search, "a"));
            Files.writeString(first, "a => changed");
            Files.writeString(second, "a => b => c");
            assertThrows(IllegalArgumentException.class, () -> analyzers.reload(registry, index, null, false));
            assertEquals(List.of("first"), terms(search, "a"));
        }
    }

    @Test
    public void newAnalyzerUsesRulesParsedWithItsNewPrefixAfterAnOldPoll() throws Exception {
        var env = environment(temp.getRoot().toPath());
        var rules = env.configDir().resolve("rules.txt");
        var stopwords = env.configDir().resolve("stopwords.txt");
        Files.writeString(rules, "a => first");
        Files.writeString(stopwords, "");
        AnalysisPlugin stopPlugin = new AnalysisPlugin() {
            @Override
            public Map<String, AnalysisProvider<TokenFilterFactory>> getTokenFilters() {
                return Map.of("test_stop", (index, environment, name, settings) -> {
                    var words = new CharArraySet(Files.readAllLines(stopwords), false);
                    return new TokenFilterFactory() {
                        public String name() { return name; }
                        public TokenStream create(TokenStream input) { return new StopFilter(input, words); }
                    };
                });
            }
        };
        var configured = indexSettings("dynamic_synonym_graph");
        var settings = Settings.builder().put(configured.getSettings())
            .put("index.analysis.filter.prefix.type", "test_stop")
            .put("index.analysis.filter.rules.lenient", true)
            .put("index.analysis.filter.rules.interval", 1)
            .putList("index.analysis.analyzer.search_rules.filter", "prefix", "rules").build();
        var index = new IndexSettings(IndexMetadata.builder("test").settings(settings).build(), Settings.EMPTY);
        try (var plugin = new DynamicSynonymPlugin();
             var registry = new AnalysisModule(env, List.of(plugin, stopPlugin), new StablePluginsRegistry()).getAnalysisRegistry();
             var analyzers = registry.build(IndexCreationContext.CREATE_INDEX, index)) {
            var search = analyzers.get("search_rules");
            var previous = ((ReloadableCustomAnalyzer) search.analyzer()).getComponents();
            try (var oldChain = new CustomAnalyzer(previous.getTokenizerFactory(), previous.getCharFilters(), previous.getTokenFilters())) {
                Files.writeString(stopwords, "staged\nblocked\n");
                Files.writeString(rules, "a => staged");
                assertEquals(List.of("search_rules"), analyzers.reload(registry, index, null, false));
                Files.writeString(rules, "a => blocked");
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                while (!terms(oldChain, "a").equals(List.of("blocked")) && System.nanoTime() < deadline) {
                    Thread.sleep(25);
                }
                assertEquals(List.of("blocked"), terms(oldChain, "a"));
                assertEquals(List.of("a"), terms(search, "a"));
            }
        }
    }

    private static IndexSettings indexSettings(String kind) {
        Settings settings = Settings.builder()
            .put("index.version.created", IndexVersion.current())
            .put("index.number_of_shards", 1).put("index.number_of_replicas", 0)
            .put("index.analysis.filter.rules.type", kind)
            .put("index.analysis.filter.rules.synonyms_path", "rules.txt")
            .put("index.analysis.filter.rules.interval", 3600)
            .put("index.analysis.filter.rules.updateable", true)
            .put("index.analysis.analyzer.search_rules.tokenizer", "standard")
            .putList("index.analysis.analyzer.search_rules.filter", "rules").build();
        return new IndexSettings(IndexMetadata.builder("test").settings(settings).build(), Settings.EMPTY);
    }

    private static Set<Long> pollers() {
        return Thread.getAllStackTraces().keySet().stream()
            .filter(thread -> thread.getName().startsWith("monitor-synonym-Thread-"))
            .map(Thread::threadId).collect(Collectors.toSet());
    }

    private static Set<Long> pollersStartedSince(Set<Long> before) {
        Set<Long> current = pollers();
        current.removeAll(before);
        return current;
    }
}
