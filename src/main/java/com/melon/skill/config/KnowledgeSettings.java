package com.melon.skill.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import jakarta.annotation.PostConstruct;

/** Optional retrieval pipeline settings. The default keeps the legacy path active. */
@ConfigurationProperties("knowledge")
public class KnowledgeSettings {
    private boolean enabled;
    private String mode = "shadow";
    private String datasource = "default";
    private boolean initializeSchema = true;
    private int workers = 2;
    private String embeddingRevision = "siliconflow-bge-m3-v1";
    private int recallLimit = 30;
    private int resultLimit = 6;
    private Remote remote = new Remote();
    private Query query = new Query();
    private Embedding embedding = new Embedding();
    private Rerank rerank = new Rerank();
    private Ranking ranking = new Ranking();
    public boolean isEnabled(){return enabled;} public void setEnabled(boolean v){enabled=v;}
    public String getMode(){return mode;} public void setMode(String v){mode=v;}
    public String getDatasource(){return datasource;} public void setDatasource(String v){datasource=v;}
    public boolean isInitializeSchema(){return initializeSchema;} public void setInitializeSchema(boolean v){initializeSchema=v;}
    public int getWorkers(){return workers;} public void setWorkers(int v){workers=v;}
    public String getEmbeddingRevision(){return embeddingRevision;} public void setEmbeddingRevision(String v){embeddingRevision=v;}
    public int getRecallLimit(){return recallLimit;} public void setRecallLimit(int v){recallLimit=v;}
    public int getResultLimit(){return resultLimit;} public void setResultLimit(int v){resultLimit=v;}
    public Remote getRemote(){return remote;} public void setRemote(Remote v){remote=v;}
    public Query getQuery(){return query;} public void setQuery(Query v){query=v;}
    public Embedding getEmbedding(){return embedding;} public void setEmbedding(Embedding v){embedding=v;}
    public Rerank getRerank(){return rerank;} public void setRerank(Rerank v){rerank=v;}
    public Ranking getRanking(){return ranking;} public void setRanking(Ranking v){ranking=v;}
    public boolean isActive(){return enabled && "active".equalsIgnoreCase(mode);}
    public boolean isShadow(){return enabled && "shadow".equalsIgnoreCase(mode);}
    @PostConstruct public void validate(){
        if(!java.util.Set.of("default").contains(datasource))throw new IllegalStateException("knowledge.datasource 未配置映射的数据源别名: "+datasource);
        if(resultLimit<1||resultLimit>6||recallLimit<resultLimit||workers<1)throw new IllegalStateException("knowledge 检索上限配置无效");
    }

    public static class Remote {
        private boolean allowExport;
        private int maxConcurrency=4, maxCallsPerTurn=3, retries;
        private long modelBudgetMs=1500;
        public boolean isAllowExport(){return allowExport;} public void setAllowExport(boolean v){allowExport=v;}
        public int getMaxConcurrency(){return maxConcurrency;} public void setMaxConcurrency(int v){maxConcurrency=v;}
        public int getMaxCallsPerTurn(){return maxCallsPerTurn;} public void setMaxCallsPerTurn(int v){maxCallsPerTurn=v;}
        public int getRetries(){return retries;} public void setRetries(int v){retries=v;}
        public long getModelBudgetMs(){return modelBudgetMs;} public void setModelBudgetMs(long v){modelBudgetMs=v;}
    }
    public static class Query {
        private String provider="siliconflow", url="https://api.siliconflow.cn/v1/chat/completions", apiKey="";
        private String model="Qwen/Qwen3-8B", promptRevision="bilingual-v1";
        private boolean enableThinking, stream, persistOutput;
        private double temperature=.1;
        private int maxTokens=256, maxConcepts=6;
        private long timeoutMs=800;
        public String getProvider(){return provider;} public void setProvider(String v){provider=v;}
        public String getUrl(){return url;} public void setUrl(String v){url=v;}
        public String getApiKey(){return apiKey;} public void setApiKey(String v){apiKey=v;}
        public String getModel(){return model;} public void setModel(String v){model=v;}
        public String getPromptRevision(){return promptRevision;} public void setPromptRevision(String v){promptRevision=v;}
        public boolean isEnableThinking(){return enableThinking;} public void setEnableThinking(boolean v){enableThinking=v;}
        public boolean isStream(){return stream;} public void setStream(boolean v){stream=v;}
        public boolean isPersistOutput(){return persistOutput;} public void setPersistOutput(boolean v){persistOutput=v;}
        public double getTemperature(){return temperature;} public void setTemperature(double v){temperature=v;}
        public int getMaxTokens(){return maxTokens;} public void setMaxTokens(int v){maxTokens=v;}
        public int getMaxConcepts(){return maxConcepts;} public void setMaxConcepts(int v){maxConcepts=v;}
        public long getTimeoutMs(){return timeoutMs;} public void setTimeoutMs(long v){timeoutMs=v;}
    }
    public static class Embedding {
        private String provider="siliconflow", url="https://api.siliconflow.cn/v1/embeddings", apiKey="", model="BAAI/bge-m3";
        private int expectedDimension=1024, indexBatchSize=8, indexConcurrency=1;
        private long timeoutMs=800;
        public String getProvider(){return provider;} public void setProvider(String v){provider=v;}
        public String getUrl(){return url;} public void setUrl(String v){url=v;}
        public String getApiKey(){return apiKey;} public void setApiKey(String v){apiKey=v;}
        public String getModel(){return model;} public void setModel(String v){model=v;}
        public int getExpectedDimension(){return expectedDimension;} public void setExpectedDimension(int v){expectedDimension=v;}
        public int getIndexBatchSize(){return indexBatchSize;} public void setIndexBatchSize(int v){indexBatchSize=v;}
        public int getIndexConcurrency(){return indexConcurrency;} public void setIndexConcurrency(int v){indexConcurrency=v;}
        public long getTimeoutMs(){return timeoutMs;} public void setTimeoutMs(long v){timeoutMs=v;}
    }
    public static class Rerank {
        private String provider="remote", url="https://api.siliconflow.cn/v1/rerank", apiKey="", model="BAAI/bge-reranker-v2-m3";
        private long timeoutMs=700;
        private boolean returnDocuments;
        public String getProvider(){return provider;} public void setProvider(String v){provider=v;}
        public String getUrl(){return url;} public void setUrl(String v){url=v;}
        public String getApiKey(){return apiKey;} public void setApiKey(String v){apiKey=v;}
        public String getModel(){return model;} public void setModel(String v){model=v;}
        public long getTimeoutMs(){return timeoutMs;} public void setTimeoutMs(long v){timeoutMs=v;}
        public boolean isReturnDocuments(){return returnDocuments;} public void setReturnDocuments(boolean v){returnDocuments=v;}
    }
    public static class Ranking {
        private String lexical="bm25f", conceptMerge="max", fusion="weighted-rrf", indexRevision="scene-v1", fallback="original-keyword";
        private double translationBoost=.8, lexicalWeight=.5, semanticWeight=.5;
        private int rrfK=60, documentVectors=2;
        public String getLexical(){return lexical;} public void setLexical(String v){lexical=v;}
        public String getConceptMerge(){return conceptMerge;} public void setConceptMerge(String v){conceptMerge=v;}
        public String getFusion(){return fusion;} public void setFusion(String v){fusion=v;}
        public String getIndexRevision(){return indexRevision;} public void setIndexRevision(String v){indexRevision=v;}
        public String getFallback(){return fallback;} public void setFallback(String v){fallback=v;}
        public double getTranslationBoost(){return translationBoost;} public void setTranslationBoost(double v){translationBoost=v;}
        public double getLexicalWeight(){return lexicalWeight;} public void setLexicalWeight(double v){lexicalWeight=v;}
        public double getSemanticWeight(){return semanticWeight;} public void setSemanticWeight(double v){semanticWeight=v;}
        public int getRrfK(){return rrfK;} public void setRrfK(int v){rrfK=v;}
        public int getDocumentVectors(){return documentVectors;} public void setDocumentVectors(int v){documentVectors=v;}
    }
}
