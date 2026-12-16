package com.melon.skill.retrieval;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.melon.skill.config.KnowledgeSettings;
import com.melon.skill.statistics.StatisticsCollector;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.http.*;
import java.time.Duration;
import java.util.*;

/** SiliconFlow BGE-M3 adapter with strict dimension and finite-value checks. */
@Component
public final class EmbeddingProvider {
    private final KnowledgeSettings settings;
    private final ObjectMapper json;
    private final StatisticsCollector statistics;
    private final HttpClient client;
    public EmbeddingProvider(KnowledgeSettings settings,ObjectMapper json,StatisticsCollector statistics){
        this.settings=settings;this.json=json;this.statistics=statistics;
        this.client=HttpClient.newBuilder().connectTimeout(Duration.ofMillis(Math.max(1,settings.getEmbedding().getTimeoutMs()))).build();
    }
    public List<float[]> embed(List<String> texts,String requestId,String turnId,String source) {
        if(texts==null||texts.isEmpty())return List.of();
        var cfg=settings.getEmbedding(); long started=System.nanoTime(); String outcome="ERROR";
        try {
            if(!settings.isEnabled()||!settings.getRemote().isAllowExport()||cfg.getApiKey().isBlank()) throw new IllegalStateException("embedding disabled");
            ObjectNode body=json.createObjectNode().put("model",cfg.getModel()).put("encoding_format","float");
            var input=body.putArray("input"); texts.forEach(input::add);
            HttpRequest req=HttpRequest.newBuilder(URI.create(cfg.getUrl())).timeout(Duration.ofMillis(Math.max(1,cfg.getTimeoutMs())))
                    .header("Authorization","Bearer "+cfg.getApiKey()).header("Content-Type","application/json")
                    .POST(HttpRequest.BodyPublishers.ofByteArray(json.writeValueAsBytes(body))).build();
            HttpResponse<String> response=client.send(req,HttpResponse.BodyHandlers.ofString());
            if(response.statusCode()<200||response.statusCode()>=300)throw new IllegalStateException("embedding status");
            JsonNode root=json.readTree(response.body());
            List<float[]> result=new ArrayList<>();
            for(JsonNode row:root.path("data")){
                JsonNode values=row.path("embedding"); if(!values.isArray()||values.size()!=cfg.getExpectedDimension()) throw new IllegalArgumentException("embedding dimension");
                float[] vector=new float[values.size()]; double norm=0;
                for(int i=0;i<vector.length;i++){vector[i]=(float)values.get(i).asDouble(); if(!Float.isFinite(vector[i]))throw new IllegalArgumentException("embedding value"); norm+=vector[i]*vector[i];}
                if(norm==0)throw new IllegalArgumentException("zero embedding"); result.add(vector);
            }
            if(result.size()!=texts.size())throw new IllegalArgumentException("embedding count");
            outcome="SUCCESS"; return result;
        }catch(Exception error){return List.of();}
        finally{statistics.external(requestId,turnId,source,"embedding",cfg.getProvider(),cfg.getModel(),outcome,(System.nanoTime()-started)/1_000_000,texts.size(),null,null,null);}
    }
}
