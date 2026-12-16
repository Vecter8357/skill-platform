package com.melon.skill.retrieval;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.melon.skill.config.KnowledgeSettings;
import com.melon.skill.memory.AgentSkills;
import com.melon.skill.statistics.StatisticsCollector;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.http.*;
import java.time.Duration;
import java.util.*;

/** SiliconFlow BGE reranker. Invalid responses simply preserve fusion order. */
@Component
public final class Reranker {
    private final KnowledgeSettings settings; private final ObjectMapper json; private final StatisticsCollector stats; private final HttpClient client;
    public Reranker(KnowledgeSettings settings,ObjectMapper json,StatisticsCollector stats){this.settings=settings;this.json=json;this.stats=stats;this.client=HttpClient.newHttpClient();}
    public List<AgentSkills.View> rerank(String summary,List<AgentSkills.View> candidates,String requestId,String turnId){
        if(candidates.size()<=settings.getResultLimit()||summary==null||summary.isBlank())return candidates;
        var cfg=settings.getRerank(); long started=System.nanoTime(); String outcome="ERROR";
        try{
            if(!settings.isEnabled()||!settings.getRemote().isAllowExport()||cfg.getApiKey().isBlank())return candidates;
            ObjectNode body=json.createObjectNode().put("model",cfg.getModel()).put("query",summary).put("top_n",settings.getResultLimit()).put("return_documents",false);
            var docs=body.putArray("documents"); candidates.stream().limit(settings.getRecallLimit()).forEach(v->docs.add(v.title()+"\n"+v.description()+"\n"+Objects.toString(v.usageScenario(),"")));
            HttpRequest req=HttpRequest.newBuilder(URI.create(cfg.getUrl())).timeout(Duration.ofMillis(Math.max(1,cfg.getTimeoutMs())))
                    .header("Authorization","Bearer "+cfg.getApiKey()).header("Content-Type","application/json")
                    .POST(HttpRequest.BodyPublishers.ofByteArray(json.writeValueAsBytes(body))).build();
            HttpResponse<String> response=client.send(req,HttpResponse.BodyHandlers.ofString());
            if(response.statusCode()<200||response.statusCode()>=300)throw new IllegalStateException("rerank status");
            JsonNode result=json.readTree(response.body());
            Set<Integer> seen=new HashSet<>(); List<AgentSkills.View> ordered=new ArrayList<>();
            for(JsonNode row:result.path("results")){int index=row.path("index").asInt(-1); if(index<0||index>=Math.min(candidates.size(),settings.getRecallLimit())||!seen.add(index))throw new IllegalArgumentException("rerank index"); ordered.add(candidates.get(index));}
            if(ordered.isEmpty())return candidates; outcome="SUCCESS"; return ordered;
        }catch(Exception ignored){return candidates;}
        finally{stats.external(requestId,turnId,"online-retrieval","rerank",cfg.getProvider(),cfg.getModel(),outcome,(System.nanoTime()-started)/1_000_000,Math.min(candidates.size(),settings.getRecallLimit()),null,null,null);}
    }
}
