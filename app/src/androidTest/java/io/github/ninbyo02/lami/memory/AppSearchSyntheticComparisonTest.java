package io.github.ninbyo02.lami.memory;

import android.app.appsearch.*;
import android.content.Context;
import android.util.Log;
import androidx.test.platform.app.InstrumentationRegistry;
import org.junit.Test;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Consumer;
import static org.junit.Assert.*;

/** DB-05d actual platform adapter probe. Only generated fixture text; never reads the app memory DB. */
public class AppSearchSyntheticComparisonTest {
    private static final String TYPE = "SyntheticMemory";
    private static final String NS = "synthetic";
    private static final Executor DIRECT = Runnable::run;

    private static <T> T await(Consumer<Consumer<AppSearchResult<T>>> start) throws Exception {
        CompletableFuture<T> future = new CompletableFuture<>();
        start.accept(result -> {
            if (result.isSuccess()) future.complete(result.getResultValue());
            else future.completeExceptionally(new IllegalStateException("AppSearch error " + result.getResultCode()));
        });
        return future.get(30, TimeUnit.SECONDS);
    }

    private static void schema(AppSearchSession session, SetSchemaRequest request) throws Exception {
        AppSearchSyntheticComparisonTest.<SetSchemaResponse>await(
                callback -> session.setSchema(request, DIRECT, DIRECT, callback));
    }

    private static void batch(Consumer<BatchResultCallback<String, Void>> start) throws Exception {
        CompletableFuture<Boolean> future = new CompletableFuture<>();
        start.accept(new BatchResultCallback<String, Void>() {
            @Override public void onResult(AppSearchBatchResult<String, Void> result) {
                future.complete(result.isSuccess());
            }
            @Override public void onSystemError(Throwable error) { future.completeExceptionally(error); }
        });
        assertTrue(future.get(30, TimeUnit.SECONDS));
    }

    private static Set<String> search(AppSearchSession session, String query) throws Exception {
        SearchSpec spec = new SearchSpec.Builder().addFilterNamespaces(NS).addFilterSchemas(TYPE)
                .setTermMatch(SearchSpec.TERM_MATCH_PREFIX).setResultCountPerPage(50).build();
        Set<String> ids = new HashSet<>();
        try (SearchResults results = session.search(query, spec)) {
            while (true) {
                List<SearchResult> page = await(callback -> results.getNextPage(DIRECT, callback));
                if (page.isEmpty()) break;
                for (SearchResult result : page) ids.add(result.getGenericDocument().getId());
                if (ids.size() > 128) throw new IllegalStateException("Unexpected fixture scope");
            }
        }
        return ids;
    }

    @Test public void compareJapaneseLiteralRecallAndRemoval() throws Exception {
        // Instrumentation context isolates the fixture from production app data.
        Context context = InstrumentationRegistry.getInstrumentation().getContext();
        AppSearchManager manager = Objects.requireNonNull(context.getSystemService(AppSearchManager.class));
        String database = "lami_synthetic_" + UUID.randomUUID().toString().replace("-", "");
        AppSearchSession session = await(c -> manager.createSearchSession(
                new AppSearchManager.SearchContext.Builder(database).build(), DIRECT, c));
        try (AppSearchSession ignored = session) {
            try {
                AppSearchSchema type = new AppSearchSchema.Builder(TYPE)
                        .addProperty(new AppSearchSchema.StringPropertyConfig.Builder("text")
                                .setCardinality(AppSearchSchema.PropertyConfig.CARDINALITY_REQUIRED)
                                .setIndexingType(AppSearchSchema.StringPropertyConfig.INDEXING_TYPE_PREFIXES)
                                .setTokenizerType(AppSearchSchema.StringPropertyConfig.TOKENIZER_TYPE_PLAIN).build())
                        .build();
                schema(session, new SetSchemaRequest.Builder().addSchemas(type)
                        .setSchemaTypeDisplayedBySystem(TYPE, false).setForceOverride(true).build());
                Map<String, String> corpus = new HashMap<>();
                PutDocumentsRequest.Builder put = new PutDocumentsRequest.Builder();
                for (int i=0; i<128; i++) {
                    String id = "fixture_" + i;
                    String text = "日本語検索実験 合成分類番号" + (i%8) + (i%3==0 ? " 電気数学" : " 日常知識");
                    corpus.put(id, text);
                    GenericDocument doc = new GenericDocument.Builder<>(NS, id, TYPE)
                            .setPropertyString("text", text).setTtlMillis(60*60*1000).build();
                    put.addGenericDocuments(doc);
                }
                batch(c -> session.put(put.build(), DIRECT, c));
                for (String q : Arrays.asList("日本語", "検索", "電気数学", "分類番号3", "存在しない")) {
                    Set<String> exact = new HashSet<>();
                    for (Map.Entry<String,String> row : corpus.entrySet()) if (row.getValue().contains(q)) exact.add(row.getKey());
                    long begin = System.nanoTime();
                    Set<String> hits = search(session, q);
                    long elapsed = System.nanoTime()-begin;
                    assertTrue(corpus.keySet().containsAll(hits));
                    Set<String> intersection = new HashSet<>(hits); intersection.retainAll(exact);
                    Log.i("LamiDb05d", "synthetic query exact=" + exact.size() + " returned=" + hits.size()
                            + " overlap=" + intersection.size() + " ns=" + elapsed);
                }
                batch(c -> session.remove(new RemoveByDocumentIdRequest.Builder(NS).addIds("fixture_0").build(), DIRECT,c));
                assertFalse(search(session,"電気数学").contains("fixture_0"));
            } finally {
                schema(session,new SetSchemaRequest.Builder().setForceOverride(true).build());
            }
        }
    }
}
