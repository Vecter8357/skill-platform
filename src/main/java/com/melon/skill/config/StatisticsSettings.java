package com.melon.skill.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties("skill-platform.statistics")
public class StatisticsSettings {
    private String timezone="Asia/Shanghai";
    private int detailRetentionDays=7, aggregateRetentionDays=90, flushIntervalSeconds=30;
    private PlatformCallSettings platformCalls = new PlatformCallSettings();
    private ExternalModelCallSettings externalModelCalls = new ExternalModelCallSettings();
    public String getTimezone(){return timezone;} public void setTimezone(String v){timezone=v;}
    public int getDetailRetentionDays(){return detailRetentionDays;} public void setDetailRetentionDays(int v){detailRetentionDays=v;}
    public int getAggregateRetentionDays(){return aggregateRetentionDays;} public void setAggregateRetentionDays(int v){aggregateRetentionDays=v;}
    public int getFlushIntervalSeconds(){return flushIntervalSeconds;} public void setFlushIntervalSeconds(int v){flushIntervalSeconds=v;}
    public PlatformCallSettings getPlatformCalls(){return platformCalls;} public void setPlatformCalls(PlatformCallSettings v){platformCalls=v;}
    public ExternalModelCallSettings getExternalModelCalls(){return externalModelCalls;} public void setExternalModelCalls(ExternalModelCallSettings v){externalModelCalls=v;}
    public boolean isCostEstimationEnabled(){return externalModelCalls!=null&&externalModelCalls.isCostEstimationEnabled();}
    public boolean platformEnabled(){return platformCalls!=null&&platformCalls.isEnabled();}
    public boolean externalEnabled(){return externalModelCalls!=null&&externalModelCalls.isEnabled();}
    public static class PlatformCallSettings { private boolean enabled=true; public boolean isEnabled(){return enabled;} public void setEnabled(boolean v){enabled=v;} }
    public static class ExternalModelCallSettings { private boolean enabled=true; private boolean costEstimationEnabled; public boolean isEnabled(){return enabled;} public void setEnabled(boolean v){enabled=v;} public boolean isCostEstimationEnabled(){return costEstimationEnabled;} public void setCostEstimationEnabled(boolean v){costEstimationEnabled=v;} }
}
