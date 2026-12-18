package com.novibe;

import com.novibe.common.data_sources.ExcludeRedirectSettingsLoader;
import com.novibe.common.service.ExcludeRedirectCheckService;
import com.novibe.dns.next_dns.http.NextDnsRewriteClient;
import com.novibe.dns.next_dns.http.dto.request.CreateRewriteDto;
import com.novibe.dns.next_dns.http.dto.response.rewrite.RewriteDto;
import com.novibe.dns.next_dns.http.dto.response.rewrite.SingleRewriteResponse;
import com.novibe.dns.next_dns.service.NextDnsRewriteService;
import java.nio.file.*;
import java.util.*;

public class SelectionCheck {
    public static void main(String[] args) throws Exception {
        App.commonContext = new org.springframework.context.annotation.AnnotationConfigApplicationContext("com.novibe.common");
        var rows = new HashMap<String, RewriteDto>();
        var fake = new NextDnsRewriteClient() {
            public List<RewriteDto> fetchRewrites() { return List.copyOf(rows.values()); }
            public SingleRewriteResponse deleteRewriteById(String id) { rows.remove(id); return null; }
            public SingleRewriteResponse saveRewrite(CreateRewriteDto rule) {
                if (rows.size() >= 500) throw new AssertionError();
                rows.put(rule.name(), new RewriteDto(rule.name(), rule.name(), rule.content()));
                return null;
            }
        };
        var service = new NextDnsRewriteService(fake, new ExcludeRedirectCheckService(new ExcludeRedirectSettingsLoader()));
        for (int i=0; i<498; i++) fake.saveRewrite(new CreateRewriteDto(i+".invalid","192.0.2.1"));
        fake.saveRewrite(new CreateRewriteDto("old.jetbrains.com","192.0.2.1"));
        fake.saveRewrite(new CreateRewriteDto("api.openai.com","192.0.2.1"));
        var source = new HashMap<String, CreateRewriteDto>();
        for (String name : Files.readAllLines(Path.of("src/main/resources/selected-domains.txt"))) {
            if (!name.startsWith("#")) source.put(name,new CreateRewriteDto(name,"192.0.2.2"));
        }
        source.put("notopenai.com",new CreateRewriteDto("notopenai.com","192.0.2.1"));
        service.syncSelected(source,"preview",null);
        try { service.syncSelected(source,"apply","wrong"); throw new AssertionError(); }
        catch (IllegalStateException expected) { assert rows.size()==500; }
        var digest = java.security.MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(Path.of("plan.json")));
        service.syncSelected(source,"apply",HexFormat.of().formatHex(digest));
        assert rows.size()==source.size() && !rows.containsKey("notopenai.com");
        fake.saveRewrite(new CreateRewriteDto("manual.invalid","192.0.2.1"));
        service.syncSelected(source,"sync",null);
        assert rows.containsKey("manual.invalid");
        source.remove("api.openai.com");
        try { service.syncSelected(source,"apply",null); throw new AssertionError(); }
        catch (IllegalStateException expected) { assert rows.containsKey("api.openai.com"); }
        System.out.println("Selection checks passed");
    }
}
