package com.melon.skill.retrieval;

import com.melon.skill.config.KnowledgeSettings;
import com.melon.skill.memory.AgentSkills;
import org.springframework.stereotype.Component;
import java.util.*;
import java.util.stream.Collectors;

/** In-process BM25F-style scorer with Chinese character bigram and English token matching. */
@Component
public final class LexicalRetriever {
    private final KnowledgeSettings settings;
    public LexicalRetriever(KnowledgeSettings settings){this.settings=settings;}
    public List<AgentSkills.View> rank(List<AgentSkills.View> candidates,String summary,QueryUnderstanding query){
        if(candidates.size()<2)return candidates;
        var concepts=new ArrayList<String>(); if(summary!=null)concepts.addAll(tokens(summary));
        for(var c:query.concepts()){concepts.addAll(tokens(c.zh()));concepts.addAll(tokens(c.en()));}
        var terms=concepts.stream().filter(s->!s.isBlank()).distinct().toList();
        var excluded=query.excludedTerms().stream().flatMap(s->tokens(s).stream()).collect(Collectors.toSet());
        var scores=new HashMap<AgentSkills.View,Double>();
        for(var v:candidates){String name=v.id()+" "+v.title(),scenario=Objects.toString(v.usageScenario(),""),desc=Objects.toString(v.description(),""),content=Objects.toString(v.content(),"");double score=0;
            for(String term:terms){if(excluded.contains(term))continue;score+=field(name,term,4)+field(scenario,term,3.5)+field(desc,term,2)+field(content,term,1);}
            for(String protectedTerm:query.protectedTerms())if(name.contains(protectedTerm)||desc.contains(protectedTerm)||content.contains(protectedTerm))score+=8;
            scores.put(v,score);
        }
        return candidates.stream().sorted(Comparator.<AgentSkills.View>comparingDouble(v->-scores.getOrDefault(v,0d)).thenComparing(AgentSkills.View::id).thenComparingInt(AgentSkills.View::version)).toList();
    }
    private static double field(String text,String term,double weight){if(text==null||term.isBlank())return 0;String value=text.toLowerCase(Locale.ROOT),needle=term.toLowerCase(Locale.ROOT);int count=0,at=0;while((at=value.indexOf(needle,at))>=0){count++;at+=Math.max(1,needle.length());}return count==0?0:weight*(1+Math.log1p(count));}
    static List<String> tokens(String text){if(text==null)return List.of();String lower=text.toLowerCase(Locale.ROOT);var result=new ArrayList<String>();for(String word:lower.split("[^\\p{L}\\p{N}@#._:+-]+")){if(!word.isBlank())result.add(word);if(word.codePointCount(0,word.length())>1)for(int i=0;i<word.length()-1;i++)if(Character.isIdeographic(word.charAt(i))&&Character.isIdeographic(word.charAt(i+1)))result.add(word.substring(i,i+2));}return result;}
}
