package com.melon.skill;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.EnableAsync;
/**
 * Skill Platform 应用启动入口，负责启用定时任务、配置属性扫描并启动 Spring Boot 容器。
 */

@EnableScheduling
@EnableAsync
@ConfigurationPropertiesScan
@SpringBootApplication
public class SkillApplication {
    public static void main(String[] args) {
        SpringApplication.run(SkillApplication.class, args);
    }
}
