package com.melon.skill.statistics;

import com.melon.skill.storage.SkillStore;
import org.springframework.stereotype.Component;

import java.util.*;
import java.util.stream.Collectors;

/** Read-only aggregates for the two independent management pages. */
@Component
public final class StatisticsQuery {
    private final SkillStore store;
    private final StatisticsCollector collector;
    public StatisticsQuery(SkillStore store, StatisticsCollector collector){this.store=store;this.collector=collector;}
    public Map<String,Object> platform(){
        collector.flush();
        var rows=store.list(StatisticsCollector.PLATFORM,PlatformCallEvent.class);
        return summary(rows.stream().map(r->row("operation",r.operation(),"channel",r.channel(),"outcome",r.outcome(),"durationMillis",r.durationMillis())).toList());
    }
    public Map<String,Object> external(){
        collector.flush();
        var rows=store.list(StatisticsCollector.EXTERNAL,ExternalModelCallEvent.class);
        return summary(rows.stream().map(r->row("source",r.source(),"purpose",r.purpose(),"provider",r.provider(),"model",r.model(),"outcome",r.outcome(),"durationMillis",r.durationMillis(),"inputItems",Objects.toString(r.inputItems(),"UNKNOWN"))).toList());
    }
    private static Map<String,Object> summary(List<Map<String,Object>> values){
        var result=new LinkedHashMap<String,Object>(); result.put("total",values.size());
        result.put("byOutcome",values.stream().collect(Collectors.groupingBy(v->Objects.toString(v.get("outcome")),TreeMap::new,Collectors.counting())));
        result.put("items",values.stream().limit(500).toList()); return result;
    }
    private static Map<String,Object> row(Object... values){var result=new LinkedHashMap<String,Object>();for(int i=0;i<values.length;i+=2)result.put((String)values[i],values[i+1]);return result;}
}
