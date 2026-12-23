package com.hope.chufala.config;

import io.milvus.client.MilvusServiceClient;
import io.milvus.param.ConnectParam;
import io.milvus.param.IndexType;
import io.milvus.param.MetricType;
import org.springframework.ai.embedding.Embedding;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.embedding.EmbeddingRequest;
import org.springframework.ai.embedding.EmbeddingResponse;
import org.springframework.ai.document.Document;
import org.springframework.web.client.RestClient;
import java.util.List;
import java.util.Map;
import java.util.ArrayList;
import org.springframework.ai.embedding.TokenCountBatchingStrategy;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.ai.vectorstore.milvus.MilvusVectorStore;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Lazy;

/**
 * Milvus 向量库配置。
 *
 * <p>创建 Milvus 客户端与 VectorStore（集合 test_vector_store、IVF_FLAT 索引、
 * COSINE 距离、按 token 数分批），嵌入模型使用 dashscopeEmbeddingModel；
 * 供 RAGController 等检索场景使用。
 *
 * @author 谢光湘
 */
@Configuration
public class VectorStoreConfig {
    /** 固定嵌入端点及维度，无模型自动装配。 */
    @Bean
    @Lazy
    public EmbeddingModel dashscopeEmbeddingModel(@Value("${rag.embedding-key:}") String key) {
        if (key.isBlank()) throw new IllegalStateException("管理员检索实验未配置");
        return embeddingClient(RestClient.builder(), key);
    }

    static EmbeddingModel embeddingClient(RestClient.Builder builder, String key) {
        var http = builder.baseUrl("https://dashscope.aliyuncs.com")
                .defaultHeader("Authorization", "Bearer " + key).build();
        return new EmbeddingModel() {
            @Override public int dimensions() { return 1536; }
            @Override public float[] embed(Document document) { return embed(document.getText()); }
            @Override public EmbeddingResponse call(EmbeddingRequest request) {
                var vectors = new ArrayList<Embedding>();
                for (String text : request.getInstructions()) {
                    var body = Map.of("model", "text-embedding-v4", "input", Map.of("texts", List.of(text)),
                            "parameters", Map.of("dimension", dimensions(), "text_type", "document"));
                    var reply = http.post().uri("/api/v1/services/embeddings/text-embedding/text-embedding")
                            .body(body).retrieve().body(com.fasterxml.jackson.databind.JsonNode.class);
                    var values = reply.required("output").required("embeddings").required(0).required("embedding");
                    if (!values.isArray() || values.size() != dimensions()) throw new IllegalStateException("嵌入维度不匹配");
                    var vector = new float[dimensions()];
                    for (int i = 0; i < vector.length; i++) {
                        if (!values.get(i).isNumber()) throw new IllegalStateException("嵌入值无效");
                        vector[i] = values.get(i).floatValue();
                    }
                    vectors.add(new Embedding(vector, vectors.size()));
                }
                return new EmbeddingResponse(vectors);
            }
        };
    }

    /**
     * 创建 Milvus 客户端。
     *
     * @param host 主机
     * @param port 端口
     * @return Milvus 客户端
     */
    @Bean
    @Lazy
    public MilvusServiceClient milvusClient(
            @Value("${rag.milvus.host}") String host,
            @Value("${rag.milvus.port}") int port) {
        ConnectParam connectParam = ConnectParam.newBuilder()
                .withHost(host)
                .withPort(port)
                // 如果有鉴权，可在此处添加 .withAuthorization("username", "password")
                .build();
        return new MilvusServiceClient(connectParam);
    }

    /**
     * 创建向量库（Milvus 实现）。
     *
     * @param milvusClient    Milvus 客户端
     * @param embeddingModel  嵌入模型
     * @return 向量库
     */
    @Bean
    @Lazy
    public VectorStore vectorStore(MilvusServiceClient milvusClient, @Qualifier("dashscopeEmbeddingModel") EmbeddingModel embeddingModel) {
        return MilvusVectorStore.builder(milvusClient, embeddingModel)
                .collectionName("test_vector_store")
                .databaseName("default")
                .indexType(IndexType.IVF_FLAT)
                .metricType(MetricType.COSINE)
                .batchingStrategy(new TokenCountBatchingStrategy())
                .initializeSchema(true)
                .build();
    }
}
