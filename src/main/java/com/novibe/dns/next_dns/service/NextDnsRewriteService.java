package com.novibe.dns.next_dns.service;

import com.novibe.common.data_sources.HostsOverrideListsLoader;
import com.novibe.common.service.ExcludeRedirectCheckService;
import com.novibe.common.util.Log;
import com.novibe.dns.next_dns.http.NextDnsRateLimitedApiProcessor;
import com.novibe.dns.next_dns.http.NextDnsRewriteClient;
import com.novibe.dns.next_dns.http.dto.request.CreateRewriteDto;
import com.novibe.dns.next_dns.http.dto.response.rewrite.RewriteDto;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import com.google.gson.Gson;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Collectors;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static java.util.Objects.nonNull;

@Service
@RequiredArgsConstructor
public class NextDnsRewriteService {

    private static final int LIMIT = 500;
    private static final List<String> PRIORITY = List.of(
            "daily-cloudcode-pa.googleapis.com", "aicode.googleapis.com",
            "antigravity-pa.googleapis.com", "antigravity.googleapis.com",
            "antigravity-unleash.goog", "antigravity.google");

    private final NextDnsRewriteClient nextDnsRewriteClient;
    private final ExcludeRedirectCheckService excludeRedirectCheckService;

    public Map<String, CreateRewriteDto> buildNewRewrites(List<HostsOverrideListsLoader.BypassRoute> overrides) {
        Map<String, CreateRewriteDto> rewriteDtos = new LinkedHashMap<>();
        overrides.forEach(route -> rewriteDtos.putIfAbsent(route.website(), new CreateRewriteDto(route.website(), route.ip())));
        return rewriteDtos;
    }

    public List<CreateRewriteDto> cleanupOutdatedAndExcluded(Map<String, CreateRewriteDto> newRewriteRequests) {
        List<RewriteDto> existingRewrites = getExistingRewrites();

        List<String> outdatedIds = new ArrayList<>();
        List<String> ignoredIds = new ArrayList<>();

        for (RewriteDto existingRewrite : existingRewrites) {
            String domain = existingRewrite.name();
            String oldIp = existingRewrite.content();
            if (excludeRedirectCheckService.shouldExclude(domain)) {
                ignoredIds.add(existingRewrite.id());
                newRewriteRequests.remove(domain);
                continue;
            }
            CreateRewriteDto request = newRewriteRequests.get(domain);
            if (nonNull(request) && !request.content().equals(oldIp)) {
                outdatedIds.add(existingRewrite.id());
            } else {
                newRewriteRequests.remove(domain);
            }
        }
        newRewriteRequests.keySet().removeIf(excludeRedirectCheckService::shouldExclude);

        if (!outdatedIds.isEmpty()) {
            Log.io("Removing %s outdated rewrites from NextDNS".formatted(outdatedIds.size()));
            NextDnsRateLimitedApiProcessor.callApi(outdatedIds, nextDnsRewriteClient::deleteRewriteById);
        }
        if (!ignoredIds.isEmpty()) {
            Log.io("Removing %s excluded rewrites from NextDNS".formatted(ignoredIds.size()));
            NextDnsRateLimitedApiProcessor.callApi(ignoredIds, nextDnsRewriteClient::deleteRewriteById);
        }
        // Count actual rows after deletion, including manual and duplicate entries.
        List<RewriteDto> remaining = outdatedIds.isEmpty() && ignoredIds.isEmpty()
                ? existingRewrites : getExistingRewrites();
        var existingNames = existingRewrites.stream().map(RewriteDto::name).toList();
        var pending = new ArrayList<>(newRewriteRequests.values());
        // Stable sort preserves source order for other new domains.
        pending.sort(Comparator.comparingInt(rule -> {
            if (existingNames.contains(rule.name())) return -1;
            int rank = PRIORITY.indexOf(rule.name());
            return rank < 0 ? PRIORITY.size() : rank;
        }));
        int available = Math.max(0, LIMIT - remaining.size());
        if (pending.size() > available) {
            var skipped = pending.subList(available, pending.size());
            var missing = skipped.stream().map(CreateRewriteDto::name).filter(PRIORITY::contains).toList();
            Log.common("::warning::NextDNS limit %d: occupied=%d, planned=%d, skipped=%d, skipped priority=%s"
                    .formatted(LIMIT, remaining.size(), available, skipped.size(), missing));
            return List.copyOf(pending.subList(0, available));
        }
        return List.copyOf(pending);
    }

    @lombok.SneakyThrows
    public void syncSelected(Map<String, CreateRewriteDto> source, String mode, String confirmation) {
        if (!Set.of("preview", "apply", "sync").contains(mode)) throw new IllegalArgumentException("Invalid mode");
        Set<String> selected;
        try (var stream = getClass().getResourceAsStream("/selected-domains.txt")) {
            selected = new String(stream.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8)
                    .lines().map(String::strip).filter(s -> !s.isEmpty() && !s.startsWith("#"))
                    .collect(Collectors.toSet());
        }
        source.keySet().retainAll(selected);
        source.keySet().removeIf(excludeRedirectCheckService::shouldExclude);
        if (!source.keySet().equals(selected) || !selected.containsAll(PRIORITY) || selected.size() > LIMIT) {
            throw new IllegalStateException("Incomplete or excluded selection. No changes made.");
        }
        var before = getExistingRewrites();
        var current = new TreeMap<String, String>();
        for (var row : before) {
            if (current.put(row.name(), row.content()) != null) throw new IllegalStateException("Duplicate domain");
        }
        var target = new TreeMap<String, String>();
        source.forEach((name, rule) -> target.put(name, rule.content()));
        boolean prune = !"sync".equals(mode);
        var extra = before.stream().filter(r -> !selected.contains(r.name())).toList();
        var updates = before.stream().filter(r -> selected.contains(r.name())
                && !r.content().equals(target.get(r.name()))).toList();
        var additions = source.values().stream().filter(r -> !current.containsKey(r.name())).toList();
        Log.common("Existing=%d selected=%d add=%d update=%d remove=%d".formatted(
                before.size(), selected.size(), additions.size(), updates.size(), prune ? extra.size() : 0));
        if (prune) {
            byte[] snapshot = new Gson().toJson(List.of(current, target)).getBytes(java.nio.charset.StandardCharsets.UTF_8);
            String digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(snapshot));
            if ("preview".equals(mode)) {
                Files.write(Path.of("plan.json"), snapshot);
                Log.common("Plan SHA256=" + digest);
                return;
            }
            if (!digest.equals(confirmation)) throw new IllegalStateException("Plan changed. Preview again.");
        }
        if (!prune && current.size() + additions.size() > LIMIT) throw new IllegalStateException("Insufficient capacity");
        // Install selected parent rules before retiring older overrides below them.
        var covered = extra.stream().filter(r -> selected.stream().anyMatch(d -> r.name().endsWith("." + d))).toList();
        if (prune) {
            if (covered.size() + selected.size() > LIMIT) throw new IllegalStateException("Insufficient capacity");
            deleteRows(extra.stream().filter(r -> !covered.contains(r)).toList());
        }
        saveRewrites(additions);
        for (var row : updates) {
            deleteRows(List.of(row));
            saveRewrites(List.of(source.get(row.name())));
        }
        verifySelected(target, false);
        if (prune && !covered.isEmpty()) deleteRows(covered);
        verifySelected(target, prune);
        Log.common("Verified selected rewrites=" + selected.size());
    }

    private void deleteRows(List<RewriteDto> rows) {
        NextDnsRateLimitedApiProcessor.callApi(rows.stream().map(RewriteDto::id).toList(),
                nextDnsRewriteClient::deleteRewriteById);
    }

    private void verifySelected(Map<String, String> target, boolean exact) {
        var actual = getExistingRewrites().stream().collect(Collectors.toMap(RewriteDto::name, RewriteDto::content));
        if (!actual.entrySet().containsAll(target.entrySet()) || (exact && actual.size() != target.size())) {
            throw new IllegalStateException("NextDNS readback mismatch");
        }
    }

    public List<RewriteDto> getExistingRewrites() {
        Log.io("Fetching existing rewrites from NextDNS");
        return nextDnsRewriteClient.fetchRewrites();
    }

    public void saveRewrites(List<CreateRewriteDto> createRewriteDtos) {
        Log.io("Saving %s new rewrites to NextDNS...".formatted(createRewriteDtos.size()));
        NextDnsRateLimitedApiProcessor.callApi(createRewriteDtos, nextDnsRewriteClient::saveRewrite);
    }

    public void removeAll() {
        Log.io("Fetching existing rewrites from NextDNS");
        List<RewriteDto> list = nextDnsRewriteClient.fetchRewrites();
        List<String> ids = list.stream().map(RewriteDto::id).toList();
        Log.io("Removing rewrites from NextDNS");
        NextDnsRateLimitedApiProcessor.callApi(ids, nextDnsRewriteClient::deleteRewriteById);
    }

}
