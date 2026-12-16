package com.melon.skill.retrieval;

import com.melon.skill.memory.AgentSkills;
import java.util.*;

/** Weighted reciprocal-rank fusion with stable ID/version tie breaking. */
public final class RankFusion {
    private RankFusion() {}
    public static List<AgentSkills.View> fuse(List<AgentSkills.View> lexical, List<AgentSkills.View> semantic,
                                               double lexicalWeight,double semanticWeight,int k){
        Map<String,Double> scores=new HashMap<>();
        Map<String,AgentSkills.View> values=new HashMap<>();
        add(lexical,lexicalWeight,k,scores,values); add(semantic,semanticWeight,k,scores,values);
        return values.values().stream().sorted(Comparator.<AgentSkills.View>comparingDouble(v -> -scores.get(v.id()+"\u0000"+v.version()))
                .thenComparing(AgentSkills.View::id).thenComparingInt(AgentSkills.View::version)).toList();
    }
    private static void add(List<AgentSkills.View> rows,double weight,int k,Map<String,Double> scores,Map<String,AgentSkills.View> values){
        for(int i=0;i<rows.size();i++){var v=rows.get(i);String key=v.id()+"\u0000"+v.version();values.put(key,v);scores.merge(key,weight/(k+i+1),Double::sum);}
    }
}
