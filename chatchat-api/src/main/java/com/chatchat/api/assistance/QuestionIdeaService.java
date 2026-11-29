package com.chatchat.api.assistance;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;
@Service
@ConditionalOnProperty(prefix="chatchat.assets",name="enabled",havingValue="true")
public class QuestionIdeaService {
    public java.util.List<Idea> generate(com.chatchat.api.assets.UserAssetService.Owner owner, String model,
            java.util.Map<String, Object> context, java.util.Collection<String> assetIds) {
        throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "CLINE_QUESTION_IDEAS_REQUIRED");
    }

    public record Idea(String title, String prompt) {}

    public static String clip(String value,int limit){return value==null?"":value.substring(0,Math.min(limit,value.length()));}
}
