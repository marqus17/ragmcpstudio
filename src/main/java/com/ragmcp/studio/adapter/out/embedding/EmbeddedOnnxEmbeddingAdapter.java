package com.ragmcp.studio.adapter.out.embedding;

import com.ragmcp.studio.domain.model.EmbeddingModelInfo;
import com.ragmcp.studio.domain.port.EmbeddingPort;
import dev.langchain4j.data.embedding.Embedding;
import dev.langchain4j.model.embedding.EmbeddingModel;
import dev.langchain4j.model.embedding.onnx.allminilml6v2q.AllMiniLmL6V2QuantizedEmbeddingModel;
import dev.langchain4j.model.embedding.onnx.bgesmallenv15q.BgeSmallEnV15QuantizedEmbeddingModel;
import dev.langchain4j.model.embedding.onnx.e5smallv2q.E5SmallV2QuantizedEmbeddingModel;
import dev.langchain4j.model.output.Response;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

public class EmbeddedOnnxEmbeddingAdapter implements EmbeddingPort {

    public static final String MODEL_E5_SMALL_V2_Q = "e5-small-v2-q";
    public static final String MODEL_BGE_SMALL_EN_V15_Q = "bge-small-en-v1.5-q";
    public static final String MODEL_ALL_MINILM_L6_V2_Q = "all-minilm-l6-v2-q";

    public static final String MODEL_NAME = MODEL_E5_SMALL_V2_Q;
    public static final int MODEL_DIMENSIONS = 384;

    private record ModelSpec(
            EmbeddingModelInfo info,
            String documentPrefix,
            String queryPrefix,
            Supplier<EmbeddingModel> factory
    ) {
    }

    private final Map<String, ModelSpec> registry;
    private final List<EmbeddingModelInfo> catalog;
    private final ConcurrentHashMap<String, EmbeddingModel> instances = new ConcurrentHashMap<>();

    public EmbeddedOnnxEmbeddingAdapter() {
        Map<String, ModelSpec> specs = new LinkedHashMap<>();

        specs.put(MODEL_E5_SMALL_V2_Q, new ModelSpec(
                new EmbeddingModelInfo(
                        MODEL_E5_SMALL_V2_Q,
                        "E5 Small v2 (Quantifi\u00e9)",
                        384,
                        512,
                        "~33 Mo",
                        "Principalement anglais (notions multi-langues limit\u00e9es)",
                        "Asym\u00e9trique (passage: / query:)",
                        "Recherche documentaire Q&A polyvalente",
                        "Excellent \u00e9quilibre vitesse / pr\u00e9cision pour les questions utilisateurs sur de la documentation structur\u00e9e.",
                        "Moins performant sur du fran\u00e7ais pur que sur l'anglais ; d\u00e9pend de FTS5/BM25 pour les termes m\u00e9tier fran\u00e7ais.",
                        true
                ),
                "passage: ",
                "query: ",
                E5SmallV2QuantizedEmbeddingModel::new
        ));

        specs.put(MODEL_BGE_SMALL_EN_V15_Q, new ModelSpec(
                new EmbeddingModelInfo(
                        MODEL_BGE_SMALL_EN_V15_Q,
                        "BGE Small EN v1.5 (Quantifi\u00e9)",
                        384,
                        512,
                        "~33 Mo",
                        "Anglais",
                        "Asym\u00e9trique (instruction de requ\u00eate)",
                        "Haute pr\u00e9cision de retrieval technique",
                        "Tr\u00e8s bien class\u00e9 sur MTEB Retrieval : id\u00e9al pour la documentation technique dense, les sp\u00e9cifications et le code.",
                        "Optimis\u00e9 pour l'anglais ; l\u00e9g\u00e8rement plus lent que MiniLM \u00e0 l'indexation.",
                        false
                ),
                "",
                "Represent this sentence for searching relevant passages: ",
                BgeSmallEnV15QuantizedEmbeddingModel::new
        ));

        specs.put(MODEL_ALL_MINILM_L6_V2_Q, new ModelSpec(
                new EmbeddingModelInfo(
                        MODEL_ALL_MINILM_L6_V2_Q,
                        "All-MiniLM-L6-v2 (Quantifi\u00e9)",
                        384,
                        256,
                        "~23 Mo",
                        "Anglais",
                        "Sym\u00e9trique (sans pr\u00e9fixe)",
                        "Ultra-rapide & textes courts",
                        "Le plus rapide sur CPU et le plus l\u00e9ger en m\u00e9moire : parfait pour FAQ, tickets, notes courtes ou machines modestes.",
                        "Fen\u00eatre plus courte (256 tokens) : privil\u00e9gier des chunks de 500 \u00e0 800 caract\u00e8res.",
                        false
                ),
                "",
                "",
                AllMiniLmL6V2QuantizedEmbeddingModel::new
        ));

        this.registry = Map.copyOf(specs);
        this.catalog = specs.values().stream().map(ModelSpec::info).toList();
    }

    @Override
    public String modelName() {
        return MODEL_NAME;
    }

    @Override
    public int dimensions() {
        return MODEL_DIMENSIONS;
    }

    @Override
    public List<EmbeddingModelInfo> availableModels() {
        return catalog;
    }

    @Override
    public boolean supportsModel(String modelId) {
        return modelId != null && registry.containsKey(modelId.trim());
    }

    @Override
    public EmbeddingModelInfo modelInfo(String modelId) {
        return resolveSpec(modelId).info();
    }

    @Override
    public float[] embedDocument(String text) {
        return embedDocument(MODEL_NAME, text);
    }

    @Override
    public float[] embedQuery(String text) {
        return embedQuery(MODEL_NAME, text);
    }

    @Override
    public float[] embedDocument(String modelId, String text) {
        if (text == null) {
            throw new IllegalArgumentException("text must not be null");
        }
        ModelSpec spec = resolveSpec(modelId);
        return embedRaw(spec, spec.documentPrefix() + text);
    }

    @Override
    public float[] embedQuery(String modelId, String text) {
        if (text == null) {
            throw new IllegalArgumentException("text must not be null");
        }
        ModelSpec spec = resolveSpec(modelId);
        return embedRaw(spec, spec.queryPrefix() + text);
    }

    private ModelSpec resolveSpec(String modelId) {
        String key = (modelId == null || modelId.isBlank()) ? MODEL_NAME : modelId.trim();
        ModelSpec spec = registry.get(key);
        if (spec == null) {
            throw new IllegalArgumentException(
                    "Unsupported embedded model '" + key + "'. Available models: " + registry.keySet());
        }
        return spec;
    }

    private float[] embedRaw(ModelSpec spec, String input) {
        Response<Embedding> response = getOrInitModel(spec).embed(input);
        if (response == null || response.content() == null) {
            throw new IllegalStateException("Embedded ONNX model '" + spec.info().id() + "' returned a null embedding");
        }
        float[] vector = response.content().vector();
        if (vector == null || vector.length == 0) {
            throw new IllegalStateException("Embedded ONNX model '" + spec.info().id() + "' returned an empty embedding");
        }
        return vector;
    }

    private EmbeddingModel getOrInitModel(ModelSpec spec) {
        String id = spec.info().id();
        EmbeddingModel existing = instances.get(id);
        if (existing != null) {
            return existing;
        }
        synchronized (this) {
            existing = instances.get(id);
            if (existing != null) {
                return existing;
            }
            ClassLoader previousCl = Thread.currentThread().getContextClassLoader();
            try {
                // Ensure Spring Boot LaunchedClassLoader is used even when invoked
                // from JDK HttpServer virtual threads whose TCCL cannot read BOOT-INF/lib resources.
                Thread.currentThread().setContextClassLoader(EmbeddedOnnxEmbeddingAdapter.class.getClassLoader());
                EmbeddingModel created = spec.factory().get();
                instances.put(id, created);
                return created;
            } finally {
                Thread.currentThread().setContextClassLoader(previousCl);
            }
        }
    }
}
