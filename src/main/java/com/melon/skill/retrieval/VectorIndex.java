package com.melon.skill.retrieval;

import com.melon.skill.config.KnowledgeSettings;
import com.melon.skill.memory.AgentSkills;
import com.melon.skill.storage.SkillStore;
import org.springframework.scheduling.annotation.Async;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/** H2 metadata plus a bounded in-process vector cache for current versions. */
@Component
public class VectorIndex {
    record Entry(String id,int version,String revision,String slot,String digest,float[] vector,Instant createdAt) {}
    record IndexJob(String id,int version,String revision,int attempts,String status,Instant updatedAt) {}
    private final SkillStore store; private final KnowledgeSettings settings; private final EmbeddingProvider embeddings;
    private final Map<String,Entry> entries=new ConcurrentHashMap<>();
    public VectorIndex(SkillStore store,KnowledgeSettings settings,EmbeddingProvider embeddings){
        this.store=store;this.settings=settings;this.embeddings=embeddings;
        if(settings.isInitializeSchema()) store.jdbc().execute("CREATE TABLE IF NOT EXISTS knowledge_vectors (vector_key VARCHAR(240) PRIMARY KEY, skill_id VARCHAR(80), skill_version INT, embedding_revision VARCHAR(80), slot VARCHAR(20), input_digest VARCHAR(64), vector BLOB, created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP)");
        try {
            store.jdbc().query("SELECT skill_id,skill_version,embedding_revision,slot,input_digest,vector,created_at FROM knowledge_vectors WHERE embedding_revision=?",
                    rs->{String id=rs.getString(1);int version=rs.getInt(2);String revision=rs.getString(3);String slot=rs.getString(4);String digest=rs.getString(5);float[] vector=VectorMath.decode(rs.getBytes(6));Instant created=rs.getTimestamp(7).toInstant();Entry entry=new Entry(id,version,revision,slot,digest,vector,created);entries.put(id+":"+version+":"+revision+":"+slot.substring(4),entry);},settings.getEmbeddingRevision());
        } catch (org.springframework.jdbc.BadSqlGrammarException ignored) {
            if (settings.isInitializeSchema()) throw ignored;
        }
    }
    @Async("knowledgeIndexExecutor")
    @org.springframework.transaction.event.TransactionalEventListener(phase=org.springframework.transaction.event.TransactionPhase.AFTER_COMMIT, fallbackExecution=true)
    public void published(PublishedSkillEvent event){index(event.skill(),null,null);}
    @Scheduled(fixedDelayString="${knowledge.index-schedule-ms:30000}", initialDelayString="${knowledge.index-schedule-ms:30000}")
    public void retryPending(){
        if(!settings.isEnabled()||!settings.getRemote().isAllowExport())return;
        for(IndexJob job:store.byLifecycle("knowledge-index-job","PENDING",2,IndexJob.class)){
            var skill=store.get("agent-skill",job.id(),job.version(),AgentSkills.Version.class).orElse(null);
            if(skill==null||skill.status()!=AgentSkills.Status.PUBLISHED){store.save("knowledge-index-job",job.id()+":"+job.version(),0,new IndexJob(job.id(),job.version(),job.revision(),job.attempts(),"DONE",Instant.now()),"DONE");continue;}
            index(skill.skill(),null,null);
        }
    }
    public void index(AgentSkills.View skill,String requestId,String turnId){
        if(!settings.isEnabled()||!settings.getRemote().isAllowExport())return;
        String jobKey=skill.id()+":"+skill.version();
        var job=store.get("knowledge-index-job",jobKey,0,IndexJob.class).orElse(new IndexJob(skill.id(),skill.version(),settings.getEmbeddingRevision(),0,"PENDING",Instant.now()));
        store.save("knowledge-index-job",jobKey,0,job,"PENDING");
        String[] texts={skill.title()+"\n"+skill.description(),Objects.toString(skill.usageScenario(),"")};
        List<float[]> vectors=embeddings.embed(List.of(texts),requestId,turnId,"index-incremental");
        if(vectors.size()!=2){int attempts=job.attempts()+1;store.save("knowledge-index-job",jobKey,0,new IndexJob(skill.id(),skill.version(),settings.getEmbeddingRevision(),attempts,attempts>=5?"FAILED":"PENDING",Instant.now()),attempts>=5?"FAILED":"PENDING");return;}
        for(int i=0;i<2;i++){String key=key(skill.id(),skill.version(),i);Entry entry=new Entry(skill.id(),skill.version(),settings.getEmbeddingRevision(),"slot"+i,digest(texts[i]),vectors.get(i),Instant.now());entries.put(key,entry);store.save("knowledge-vector",key,0,entry);store.jdbc().update("MERGE INTO knowledge_vectors (vector_key,skill_id,skill_version,embedding_revision,slot,input_digest,vector) KEY(vector_key) VALUES (?,?,?,?,?,?,?)",key,skill.id(),skill.version(),settings.getEmbeddingRevision(),"slot"+i,entry.digest(),VectorMath.encode(entry.vector()));}
        store.save("knowledge-index-job",jobKey,0,new IndexJob(skill.id(),skill.version(),settings.getEmbeddingRevision(),job.attempts(),"DONE",Instant.now()),"DONE");
    }
    public Map<String,Double> rank(Collection<AgentSkills.View> candidates,float[] query,String revision){
        Map<String,Double> scores=new HashMap<>();
        for(var c:candidates){double best=0;for(int i=0;i<2;i++){Entry e=entries.get(key(c.id(),c.version(),i));if(e!=null&&e.revision().equals(revision))best=Math.max(best,VectorMath.cosine(e.vector(),query));}scores.put(c.id()+"\u0000"+c.version(),best);}return scores;
    }
    private String key(String id,int version,int slot){return id+":"+version+":"+settings.getEmbeddingRevision()+":"+slot;}
    private String digest(String text){return com.melon.skill.support.Digests.sha256(text.getBytes(java.nio.charset.StandardCharsets.UTF_8));}
}
