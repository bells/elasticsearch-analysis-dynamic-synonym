package com.bellszhu.elasticsearch.plugin.synonym.analysis;

import java.io.IOException;
import org.apache.lucene.analysis.synonym.SynonymMap;

public interface SynonymFile extends AutoCloseable {
    SynonymMap reloadSynonymMap() throws IOException;

    boolean isNeedReloadSynonymMap() throws IOException;

    /** Returns null when the committed version is still current. */
    default SynonymMap reloadIfChanged() throws IOException {
        return isNeedReloadSynonymMap() ? reloadSynonymMap() : null;
    }

    @Override
    default void close() throws IOException {
    }
}
