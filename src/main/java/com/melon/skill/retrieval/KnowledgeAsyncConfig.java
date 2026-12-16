package com.melon.skill.retrieval;

import com.melon.skill.config.KnowledgeSettings;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.beans.factory.annotation.Qualifier;

@Configuration
public class KnowledgeAsyncConfig {
    @Bean(name="knowledgeIndexExecutor")
    ThreadPoolTaskExecutor knowledgeIndexExecutor(KnowledgeSettings settings){
        var executor=new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(1);executor.setMaxPoolSize(1);executor.setQueueCapacity(32);
        executor.setThreadNamePrefix("knowledge-index-");executor.initialize();return executor;
    }
    @Bean(name="knowledgeRemoteExecutor")
    ThreadPoolTaskExecutor knowledgeRemoteExecutor(KnowledgeSettings settings){
        var executor=new ThreadPoolTaskExecutor();int workers=Math.max(1,Math.min(4,settings.getRemote().getMaxConcurrency()));
        executor.setCorePoolSize(workers);executor.setMaxPoolSize(workers);executor.setQueueCapacity(16);
        executor.setThreadNamePrefix("knowledge-remote-");executor.initialize();return executor;
    }
}
